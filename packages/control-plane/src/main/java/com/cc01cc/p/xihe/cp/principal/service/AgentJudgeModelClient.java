package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.chat.service.JudgeModelClient;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialLeaseService;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The real transport behind {@link JudgeModelClient}; the wire contract is the
 * {@code /internal/v1/agent/judge/decide} operation in
 * {@code spec/protocol/http/src/paths/service-agent.yaml}.
 *
 * <p>One call = read the session's provider binding, issue a short-lived credential lease
 * ({@link ProviderCredentialLeaseService} reused inline — there is no separate route service),
 * POST the assembled prompt to the Agent-side {@code /internal/v1/agent/judge/decide} endpoint
 * and validate the 200 envelope. The credential never travels in the body: the Agent redeems the
 * lease exactly like the summary hop does.</p>
 *
 * <p>Fail-closed contract: a missing session/binding/lease, a non-{@code ok}
 * envelope, a blank {@code verdictText}, a 4xx/5xx or an I/O error is {@code FAILED}; only the
 * request timeout is {@code TIMEOUT}. There is no retry and no synthetic verdict. Logging keeps
 * {@code status/requestId/Kind} — never the prompt, the lease token or a response body.</p>
 *
 * <p>The thrown message carries {@code requestId=…} at its tail (reason first, bounded to 200
 * chars) because {@code JudgeDecisionService} persists the message verbatim into
 * {@code judge_decisions.error}: that is the only column that can join a failed row to the
 * {@code run_judge_client_failed} log line, and no schema change is needed for it.</p>
 */
@Component
public class AgentJudgeModelClient implements JudgeModelClient {

    private static final Logger logger = LoggerFactory.getLogger(AgentJudgeModelClient.class);

    private static final String JUDGE_PATH = "/internal/v1/agent/judge/decide";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final long DEFAULT_TIMEOUT_MS = 8_000L;
    /** The lease only has to outlive one bounded judge call (8 s hard cap). */
    static final Duration LEASE_TTL = Duration.ofSeconds(30);
    private static final int REASON_MAX_CHARS = 200;
    /** {@code " requestId="} + a UUID (47 chars) — kept in the middle so truncation cannot eat it. */
    private static final int REQUEST_ID_SUFFIX_RESERVE = 48;
    private static final int PROBLEM_CODE_MAX_CHARS = 60;

    private final SessionRepository sessionRepository;
    private final ProviderConnectionRepository providerConnections;
    private final ProviderCredentialLeaseService credentialLeases;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String agentBaseUrl;
    private final String agentApiToken;
    private final long timeoutMs;

    public AgentJudgeModelClient(SessionRepository sessionRepository,
                                 ProviderConnectionRepository providerConnections,
                                 ProviderCredentialLeaseService credentialLeases,
                                 ObjectMapper objectMapper,
                                 @Value("${cp.agent-base-url:http://localhost:12632}") String agentBaseUrl,
                                 @Value("${cp.agent-api-token:}") String agentApiToken,
                                 @Value("${cp.judge.timeout-ms:8000}") long timeoutMs) {
        this.sessionRepository = sessionRepository;
        this.providerConnections = providerConnections;
        this.credentialLeases = credentialLeases;
        this.objectMapper = objectMapper;
        this.agentBaseUrl = stripTrailingSlash(agentBaseUrl);
        this.agentApiToken = agentApiToken;
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        this.httpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    @Override
    public JudgeVerdict decide(JudgeRequest request) throws JudgeException {
        String requestId = UUID.randomUUID().toString();
        LeaseContext lease = leaseContext(request, requestId);
        HttpRequest httpRequest = buildRequest(request, lease, requestId);
        long startedNanos = System.nanoTime();
        HttpResponse<String> response;
        try {
            response = httpClient.send(httpRequest,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException timeout) {
            throw failure(JudgeException.Kind.TIMEOUT,
                    "judge timed out after " + timeoutMs + "ms", requestId);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw failure(JudgeException.Kind.FAILED, "judge request interrupted", requestId);
        } catch (IOException io) {
            throw failure(JudgeException.Kind.FAILED,
                    "judge transport failed: " + io.getClass().getSimpleName(), requestId);
        }
        if (response.statusCode() != 200) {
            String code = problemCode(response.body());
            throw failure(JudgeException.Kind.FAILED, "judge agent status=" + response.statusCode()
                    + (code.isEmpty() ? "" : " code=" + code), requestId);
        }
        return verdict(response.body(), startedNanos, requestId);
    }

    /**
     * Issues the lease the Agent redeems, plus the connection's apiType the Agent cannot derive.
     *
     * <p>Egress is CP-mediated. The lease is <b>connection-scoped</b> ({@code runId=null})
     * because the dispatch endpoint refuses a run-scoped lease on the connection path, and the
     * payload must carry {@code apiTypeId}/{@code apiTypeVersion} (the lease entity has no apiType;
     * it lives on the connection) so the Agent can pick the wire shape before rendering.</p>
     */
    private LeaseContext leaseContext(JudgeRequest request, String requestId) throws JudgeException {
        if (request.sessionId() == null) {
            throw failure(JudgeException.Kind.FAILED, "judge owner context missing", requestId);
        }
        Session session = sessionRepository.findById(request.sessionId()).orElse(null);
        if (session == null) {
            throw failure(JudgeException.Kind.FAILED, "judge session not found", requestId);
        }
        String userId = session.getUserId();
        String workspaceId = session.getWorkspaceId();
        String connectionId = session.getProviderConnectionId();
        String providerId = session.getModelProvider();
        if (blank(userId) || blank(workspaceId)) {
            throw failure(JudgeException.Kind.FAILED, "judge owner context missing", requestId);
        }
        if (blank(connectionId) || blank(providerId)) {
            throw failure(JudgeException.Kind.FAILED, "judge provider binding missing", requestId);
        }
        if (blank(request.modelName())) {
            throw failure(JudgeException.Kind.FAILED, "judge model identity missing", requestId);
        }
        ProviderConnection connection = providerConnections.findById(UUID.fromString(connectionId))
                .orElse(null);
        if (connection == null || blank(connection.getApiTypeId())) {
            throw failure(JudgeException.Kind.FAILED, "judge connection binding missing", requestId);
        }
        try {
            String token = credentialLeases.issue(userId, workspaceId, request.sessionId().toString(),
                    null,
                    connectionId, providerId, request.modelName(), session.getConnectionRevision(),
                    LEASE_TTL).token();
            return new LeaseContext(token, connection.getApiTypeId(), connection.getApiTypeVersion());
        } catch (RuntimeException rejected) {
            // The lease gate can refuse (stale revision, limit, visibility); never leak its body.
            logger.warn("[LIFECYCLE] service=cp event=run_judge_client_failed requestId={} stage=lease "
                    + "failureType={}", requestId, rejected.getClass().getSimpleName());
            throw new JudgeException(JudgeException.Kind.FAILED,
                    "judge credential lease rejected" + requestIdSuffix(requestId));
        }
    }

    private HttpRequest buildRequest(JudgeRequest request, LeaseContext lease, String requestId)
            throws JudgeException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("modelProvider", request.modelProvider());
        payload.put("modelName", request.modelName());
        payload.put("prompt", request.prompt());
        payload.put("judgeCredentialLease", lease.token());
        payload.put("apiTypeId", lease.apiTypeId());
        payload.put("apiTypeVersion", lease.apiTypeVersion());
        try {
            return HttpRequest.newBuilder(URI.create(agentBaseUrl + JUDGE_PATH))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + agentApiToken)
                    .header("X-Request-Id", requestId)
                    .timeout(Duration.ofMillis(timeoutMs))
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                    .build();
        } catch (RuntimeException build) {
            throw failure(JudgeException.Kind.FAILED, "judge request could not be built", requestId);
        }
    }

    /** The 200 envelope must be JSON, {@code status=ok} and carry a non-blank verdict. */
    private JudgeVerdict verdict(String body, long startedNanos, String requestId)
            throws JudgeException {
        JsonNode envelope;
        try {
            envelope = objectMapper.readTree(body);
        } catch (JacksonException invalid) {
            throw failure(JudgeException.Kind.FAILED, "judge envelope is not JSON", requestId);
        }
        if (envelope == null || !envelope.isObject()) {
            throw failure(JudgeException.Kind.FAILED, "judge envelope is not a JSON object", requestId);
        }
        if (!"ok".equals(envelope.path("status").asText(""))) {
            throw failure(JudgeException.Kind.FAILED, "judge envelope status="
                    + truncate(envelope.path("status").asText(""), PROBLEM_CODE_MAX_CHARS), requestId);
        }
        String verdictText = envelope.path("verdictText").asText("");
        if (verdictText.isBlank()) {
            throw failure(JudgeException.Kind.FAILED, "judge envelope has no verdictText", requestId);
        }
        long latencyMs = envelope.path("latencyMs").asLong(-1L);
        if (latencyMs < 0) {
            latencyMs = elapsedMillis(startedNanos);
        }
        // Provider counters the response did not carry are recorded as 0, never guessed.
        return new JudgeVerdict(verdictText,
                Math.max(0L, envelope.path("promptTokens").asLong(0L)),
                Math.max(0L, envelope.path("completionTokens").asLong(0L)),
                latencyMs);
    }

    /** Best-effort Problem Details code for logs/messages; the status line already failed closed. */
    private String problemCode(String body) {
        try {
            JsonNode problem = objectMapper.readTree(body);
            return problem == null ? ""
                    : truncate(problem.path("code").asText(""), PROBLEM_CODE_MAX_CHARS);
        } catch (JacksonException notJson) {
            return "";
        }
    }

    private JudgeException failure(JudgeException.Kind kind, String reason, String requestId) {
        // The persisted error is bounded to 200 chars; the requestId tail must survive the bound.
        String bounded = truncate(reason, REASON_MAX_CHARS - REQUEST_ID_SUFFIX_RESERVE);
        logger.warn("[LIFECYCLE] service=cp event=run_judge_client_failed requestId={} kind={} reason={}",
                requestId, kind, bounded);
        return new JudgeException(kind, bounded + requestIdSuffix(requestId));
    }

    private static String requestIdSuffix(String requestId) {
        return " requestId=" + requestId;
    }

    private static long elapsedMillis(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String truncate(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        int codePoints = text.codePointCount(0, text.length());
        int limit = Math.min(codePoints, maxChars);
        return text.substring(0, text.offsetByCodePoints(0, limit));
    }

    private static String stripTrailingSlash(String value) {
        String trimmed = value == null ? "" : value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /** The lease token plus the connection apiType the Agent needs to pick the wire shape. */
    private record LeaseContext(String token, String apiTypeId, int apiTypeVersion) {}
}
