package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.entity.ProviderConnection;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * task-1206: one-shot probe of a saved API request template.
 *
 * <p>CP owns authorisation, the credential lease and the rate limit; the provider call is
 * delegated to the Agent (ruling 2 form (b)) because CP has no template renderer and adding
 * one here would create a second parser for the same contract.</p>
 *
 * <p>No run is created: the lease is minted with a null session and run, the Agent writes no
 * Event Sourcing events and no {@code chat_run} row appears. That is the counterproof, not
 * an ambition.</p>
 */
@Service
public class TemplateProbeService {

    /** One probe per connection per 10s; the panel disables the button for the same window. */
    static final Duration MIN_INTERVAL = Duration.ofSeconds(10);
    private static final Duration AGENT_TIMEOUT = Duration.ofSeconds(40);

    private final ProviderConnectionService connections;
    private final ProviderCredentialLeaseService leases;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String agentBaseUrl;
    private final String agentApiToken;
    private final LongSupplier nanoClock;
    private final ConcurrentHashMap<String, Long> lastProbeNanos = new ConcurrentHashMap<>();

    @Autowired
    public TemplateProbeService(
            ProviderConnectionService connections,
            ProviderCredentialLeaseService leases,
            ObjectMapper objectMapper,
            @Value("${cp.agent-base-url:http://localhost:12632}") String agentBaseUrl,
            @Value("${cp.agent-api-token:dev-token-not-secure}") String agentApiToken) {
        this(connections, leases, objectMapper, agentBaseUrl, agentApiToken, System::nanoTime);
    }

    TemplateProbeService(
            ProviderConnectionService connections,
            ProviderCredentialLeaseService leases,
            ObjectMapper objectMapper,
            String agentBaseUrl,
            String agentApiToken,
            LongSupplier nanoClock) {
        this.connections = connections;
        this.leases = leases;
        this.objectMapper = objectMapper;
        this.agentBaseUrl = agentBaseUrl;
        this.agentApiToken = agentApiToken;
        this.nanoClock = nanoClock;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    /**
     * Records an attempt for {@code connectionId} when the previous one is older than
     * {@link #MIN_INTERVAL}; package-private so the interval is testable without sleeping.
     */
    boolean tryAcquire(String connectionId, long nowNanos) {
        AtomicBoolean allowed = new AtomicBoolean(false);
        lastProbeNanos.compute(connectionId, (key, previous) -> {
            if (previous != null && nowNanos - previous < MIN_INTERVAL.toNanos()) {
                return previous;
            }
            allowed.set(true);
            return nowNanos;
        });
        return allowed.get();
    }

    public Map<String, Object> probe(
            String connectionId, String apiTypeId, int apiTypeVersion, String bodySource, String model) {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication is required");
        }
        ProviderConnection connection = connections.requireVisible(connectionId);
        if (!apiTypeId.equals(connection.getApiTypeId()) || apiTypeVersion != connection.getApiTypeVersion()) {
            throw new CpApiException(HttpStatus.CONFLICT, "API_TYPE_TEMPLATE_MISMATCH",
                    "The template's apiType does not match the connection's apiType");
        }
        if (!tryAcquire(connectionId, nanoClock.getAsLong())) {
            throw new CpApiException(HttpStatus.TOO_MANY_REQUESTS, "TEMPLATE_PROBE_RATE_LIMITED",
                    "Wait " + MIN_INTERVAL.toSeconds() + "s between probes of the same connection");
        }
        ProviderCredentialLeaseService.IssuedLease lease = leases.issue(
                userId,
                TenantContext.getWorkspaceId(),
                null,
                null,
                connectionId,
                connection.getProviderId(),
                model);
        String requestId = UUID.randomUUID().toString();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("apiTypeId", apiTypeId);
        body.put("apiTypeVersion", apiTypeVersion);
        body.put("bodySource", bodySource);
        body.put("model", model);
        body.put("providerConnectionId", connectionId);
        body.put("provider", connection.getProviderId());
        body.put("connectionRevision", connection.getRevision());
        body.put("credentialLease", lease.token());
        try {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(agentBaseUrl + "/internal/v1/agent/template-probe"))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + agentApiToken)
                    .header("X-Request-Id", requestId)
                    .timeout(AGENT_TIMEOUT)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            Map<String, Object> payload = objectMapper.readValue(
                    response.body(), new TypeReference<Map<String, Object>>() { });
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String code = String.valueOf(payload.getOrDefault("code", "TEMPLATE_PROBE_FAILED"));
                throw new CpApiException(HttpStatus.BAD_GATEWAY, code,
                        "The Agent refused the probe request");
            }
            return payload;
        } catch (CpApiException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "TEMPLATE_PROBE_UNREACHABLE",
                    "Agent probe call was interrupted", e);
        } catch (Exception e) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "TEMPLATE_PROBE_UNREACHABLE",
                    "Agent probe endpoint is unreachable", e);
        }
    }
}
