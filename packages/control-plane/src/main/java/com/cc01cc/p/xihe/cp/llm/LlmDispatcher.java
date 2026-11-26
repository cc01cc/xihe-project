package com.cc01cc.p.xihe.cp.llm;

import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.ApiInputTypeService;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import com.cc01cc.p.xihe.cp.provider.ProviderCredentialAccess;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntConsumer;

/**
 * CP-side LLM passthrough (task-1201). The Agent hands over the rendered request bytes; CP resolves
 * the bound connection, attaches the credential header in memory, forwards the bytes <b>unchanged</b>
 * and relays the provider stream back byte-for-byte while scanning usage on the side.
 *
 * <p><b>Body is read-only.</b> {@code payload} is decoded from the request and sent verbatim; CP
 * never parses-then-reserializes it, so the sha256 CP records equals the sha256 the Agent rendered.
 * The only per-request state CP adds is transport metadata (Content-Type/Accept/auth headers), which
 * travels outside the body.</p>
 *
 * <p><b>No buffering.</b> Each provider chunk is written and flushed immediately after it is read, so
 * time-to-first-byte is provider TTFT plus one copy. There is deliberately no accumulator before the
 * first write.</p>
 */
@Service
public class LlmDispatcher {

    private static final int CHUNK = 8192;

    private final ChatRunRepository chatRuns;
    private final ProviderConnectionService connections;
    private final ProviderCredentialAccess credentials;
    private final ApiInputTypeService apiTypes;
    private final LlmDispatchRecorder recorder;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public LlmDispatcher(ChatRunRepository chatRuns,
                         ProviderConnectionService connections,
                         ProviderCredentialAccess credentials,
                         ApiInputTypeService apiTypes,
                         LlmDispatchRecorder recorder,
                         ObjectMapper mapper,
                         @Value("${cp.llm.dispatch-timeout-seconds:60}") long timeoutSeconds) {
        this.chatRuns = chatRuns;
        this.connections = connections;
        this.credentials = credentials;
        this.apiTypes = apiTypes;
        this.recorder = recorder;
        this.mapper = mapper;
        this.timeoutSeconds = timeoutSeconds;
    }

    private final long timeoutSeconds;

    /**
     * Forward one dispatch. {@code statusSink} is invoked exactly once with the provider HTTP status
     * before the first response byte is written, so the caller can set the servlet status without
     * buffering the body.
     */
    public LlmDispatchResult dispatch(LlmDispatchRequest request, IntConsumer statusSink, OutputStream out)
            throws IOException, InterruptedException {
        if (request == null || isBlank(request.runId())) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_RUN_REQUIRED",
                    "runId is required");
        }
        if (isBlank(request.apiTypeId()) || request.apiTypeVersion() == null
                || request.connectionRevision() == null) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_FIELDS_REQUIRED",
                    "apiTypeId, apiTypeVersion and connectionRevision are required");
        }
        ChatRun run;
        try {
            run = chatRuns.findById(UUID.fromString(request.runId()))
                    .orElseThrow(() -> new LlmDispatchException(HttpStatus.NOT_FOUND,
                            "LLM_DISPATCH_RUN_NOT_FOUND", "run not found"));
        } catch (IllegalArgumentException badUuid) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_RUN_INVALID",
                    "runId is not a UUID");
        }
        if (isBlank(run.getProviderConnectionId())) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_CONNECTION_UNAVAILABLE",
                    "run has no bound provider connection");
        }

        ProviderConnection connection;
        try {
            connection = connections.requireUsableForOwner(
                    run.getProviderConnectionId(), run.getUserId(), run.getWorkspaceId());
        } catch (IllegalArgumentException notUsable) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_CONNECTION_UNAVAILABLE",
                    "provider connection is not ready or not accessible");
        }

        long revision = request.connectionRevision();
        if ((run.getConnectionRevision() != null && run.getConnectionRevision() != revision)
                || connection.getRevision() != revision) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "STALE_PROVIDER_CONNECTION",
                    "provider connection revision mismatch");
        }
        if (!request.apiTypeId().equals(connection.getApiTypeId())
                || connection.getApiTypeVersion() != request.apiTypeVersion()) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "API_TYPE_MISMATCH",
                    "provider connection is bound to a different API Type");
        }

        Map<String, Object> definition = apiTypes.require(request.apiTypeId(), request.apiTypeVersion());
        String shape = String.valueOf(definition.get("shape"));
        String path = String.valueOf(definition.get("path"));
        String requiredSuffix = String.valueOf(definition.get("requiredBaseSuffix"));
        LlmAuthScheme scheme;
        try {
            scheme = LlmAuthScheme.parse(String.valueOf(definition.get("authScheme")));
        } catch (IllegalArgumentException badScheme) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "API_TYPE_AUTH_SCHEME_INVALID",
                    badScheme.getMessage());
        }

        String baseUrl = connection.getBaseUrl();
        if (isBlank(baseUrl) || !baseUrl.stripTrailing().endsWith(requiredSuffix)) {
            throw new LlmDispatchException(HttpStatus.CONFLICT, "PROVIDER_BASE_URL_INVALID",
                    "provider base URL does not end with " + requiredSuffix);
        }
        URI uri = URI.create(baseUrl.stripTrailing() + path);

        byte[] payload = request.bodyBytes();
        if (payload.length == 0) {
            throw new LlmDispatchException(HttpStatus.BAD_REQUEST, "LLM_DISPATCH_BODY_REQUIRED",
                    "rendered request body is empty");
        }
        String model = readString(payload, "model");
        boolean stream = readBoolean(payload, "stream");

        String apiKey = connection.getCredentialId() == null
                ? null
                : credentials.decryptForDelivery(connection.getCredentialId());

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Content-Type", "application/json")
                .header("Accept", stream ? "text/event-stream" : "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
        scheme.headers(apiKey).forEach(builder::header);

        long startNanos = System.nanoTime();
        HttpResponse<InputStream> response =
                http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        statusSink.accept(response.statusCode());

        long ttftMs = -1;
        LlmUsageScanner.StreamScanner scanner = new LlmUsageScanner.StreamScanner(shape, mapper);
        byte[] buffer = new byte[CHUNK];
        try (InputStream in = response.body()) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                if (ttftMs < 0) {
                    ttftMs = elapsedMs(startNanos);
                }
                out.write(buffer, 0, read);
                out.flush();
                scanner.feed(buffer, 0, read);
            }
        }
        scanner.finish();
        long totalMs = elapsedMs(startNanos);

        LlmDispatchResult result = new LlmDispatchResult(
                response.statusCode(), stream, Math.max(ttftMs, 0), totalMs, scanner.latest());
        recorder.record(run, request.apiTypeId(), request.apiTypeVersion(), model, payload, result,
                scheme.token());
        return result;
    }

    private String readString(byte[] payload, String field) {
        JsonNode node = parseQuietly(payload);
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private boolean readBoolean(byte[] payload, String field) {
        JsonNode node = parseQuietly(payload);
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isBoolean() && value.asBoolean();
    }

    private JsonNode parseQuietly(byte[] payload) {
        try {
            return mapper.readTree(payload);
        } catch (IOException notJson) {
            return null;
        }
    }

    private static long elapsedMs(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
