package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.runtime.RuntimeInboundAuth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * Propagates a committed revocation to Runtime so its local verdict matches
 * CP immediately. This is a best-effort copy: CP remains authoritative, and a
 * Runtime restart reloads the persisted revocation file. The call is made
 * after commit only — a rolled-back terminal transition must not revoke.
 */
@Component
public class RunLeaseRevocationNotifier {

    private static final Logger logger = LoggerFactory.getLogger(RunLeaseRevocationNotifier.class);
    private static final String PATH = "/internal/v1/runtime/leases/revoke";

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private final String runtimeUrl;
    private final String inboundToken;
    private final ObjectMapper objectMapper;

    public RunLeaseRevocationNotifier(
            @Value("${cp.mcp.runtime-url:http://127.0.0.1:12633}") String runtimeUrl,
            @Value("${cp.runtime-inbound-token:}") String inboundToken,
            ObjectMapper objectMapper) {
        this.runtimeUrl = runtimeUrl == null ? "" : runtimeUrl.replaceAll("/+$", "");
        this.inboundToken = inboundToken;
        this.objectMapper = objectMapper;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onRevoked(AgentRunTokenService.RunLeaseRevoked event) {
        if (runtimeUrl.isBlank() || inboundToken == null || inboundToken.isBlank()) {
            logger.warn("[RUN_LEASE] service=cp event=revocation_notify_skipped reason=config_missing runId={}",
                    event.runId());
            return;
        }
        try {
            String body = objectMapper.writeValueAsString(Map.of(
                    "jti", event.tokenId().toString(),
                    "expiresAt", event.expiresAt().toString()));
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(runtimeUrl + PATH))
                    .header("Content-Type", "application/json")
                    .header(RuntimeInboundAuth.HEADER, inboundToken)
                    .timeout(Duration.ofSeconds(2))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                logger.warn("[RUN_LEASE] service=cp event=revocation_notify_failed runId={} status={}",
                        event.runId(), response.statusCode());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            logger.warn("[RUN_LEASE] service=cp event=revocation_notify_interrupted runId={}",
                    event.runId());
        } catch (Exception error) {
            logger.warn("[RUN_LEASE] service=cp event=revocation_notify_failed runId={} failureType={}",
                    event.runId(), error.getClass().getSimpleName());
        }
    }
}
