package com.cc01cc.p.xihe.cp.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

/**
 * task-1493: connectivity probe for one instance MCP entry.
 *
 * <p>The three outcomes the card requires are the only ones emitted:</p>
 * <ul>
 *   <li>{@code unreachable} — DNS/TLS/connect/timeout failure, a non-auth error status, or a body
 *       that is not a JSON-RPC response;</li>
 *   <li>{@code credential_required} — the server answers 401/403 (with or without a bound
 *       credential; a bound token that is rejected is still "needs credentials");</li>
 *   <li>{@code ready} — a 2xx JSON-RPC response (a JSON-RPC {@code error} still proves the endpoint
 *       speaks MCP, so it counts as reachable).</li>
 * </ul>
 *
 * <p>The probe sends a single {@code initialize} request, never a tool call, so it has no side
 * effect on the server. The response body is never logged or echoed; only the derived state, the
 * HTTP status and a short reason leave this class.</p>
 */
@Service
public class InstanceMcpProbeService {

    public static final String READY = "ready";
    public static final String CREDENTIAL_REQUIRED = "credential_required";
    public static final String UNREACHABLE = "unreachable";

    private static final String INITIALIZE_BODY = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
            + "\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},"
            + "\"clientInfo\":{\"name\":\"xihe-cp-probe\",\"version\":\"1\"}}}";
    private static final int MAX_DETAIL_LENGTH = 200;

    private final InstanceMcpRegistryService registry;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public InstanceMcpProbeService(InstanceMcpRegistryService registry) {
        this.registry = registry;
    }

    public ProbeOutcome probe(InstanceMcpServer row) {
        if (InstanceMcpServer.TRANSPORT_STDIO.equals(row.getTransport())) {
            return new ProbeOutcome(UNREACHABLE, null,
                    "stdio transport has no network endpoint to probe from CP; verify it in a workspace session");
        }
        if (row.getEndpoint() == null || row.getEndpoint().isBlank()
                || !registry.isAllowedEndpoint(row.getEndpoint())) {
            return new ProbeOutcome(UNREACHABLE, null, "endpoint is not an allowed outbound URL");
        }
        String bearerToken;
        try {
            bearerToken = registry.bearerTokenFor(row);
        } catch (RuntimeException credentialFailure) {
            return new ProbeOutcome(CREDENTIAL_REQUIRED, null, "bound credential could not be resolved");
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(row.getEndpoint().trim()))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", "2025-06-18")
                .POST(HttpRequest.BodyPublishers.ofString(INITIALIZE_BODY));
        if (bearerToken != null && !bearerToken.isBlank()) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        try {
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            return interpret(response.statusCode(), response.body());
        } catch (HttpTimeoutException timeout) {
            return new ProbeOutcome(UNREACHABLE, null, "request timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new ProbeOutcome(UNREACHABLE, null, "probe interrupted");
        } catch (Exception transportFailure) {
            return new ProbeOutcome(UNREACHABLE, null, reason(transportFailure));
        }
    }

    private ProbeOutcome interpret(int status, String body) {
        if (status == 401 || status == 403) {
            return new ProbeOutcome(CREDENTIAL_REQUIRED, status, "server rejected the request as unauthenticated");
        }
        if (status < 200 || status >= 300) {
            return new ProbeOutcome(UNREACHABLE, status, "server answered HTTP " + status);
        }
        String payload = unwrapSse(body);
        if (payload == null || payload.isBlank()) {
            return new ProbeOutcome(UNREACHABLE, status, "empty response body");
        }
        try {
            JsonNode root = json.readTree(payload);
            if (root != null && (root.has("jsonrpc") || root.has("result") || root.has("error"))) {
                return new ProbeOutcome(READY, status, null);
            }
        } catch (Exception notJson) {
            // Fall through to the protocol-mismatch outcome.
        }
        return new ProbeOutcome(UNREACHABLE, status, "response is not a JSON-RPC message");
    }

    /** MCP streamable HTTP may answer with SSE; the last {@code data:} line carries the message. */
    private static String unwrapSse(String body) {
        if (body == null) {
            return null;
        }
        String trimmed = body.stripLeading();
        if (!trimmed.toLowerCase(Locale.ROOT).startsWith("event:")
                && !trimmed.toLowerCase(Locale.ROOT).startsWith("data:")) {
            return body;
        }
        StringBuilder data = new StringBuilder();
        for (String line : body.split("\\R")) {
            if (line.startsWith("data:")) {
                if (data.length() > 0) {
                    data.append('\n');
                }
                data.append(line.substring("data:".length()).stripLeading());
            }
        }
        return data.length() == 0 ? null : data.toString();
    }

    /** Exception class only: messages may echo the URL (including query values) into the wire. */
    private static String reason(Exception failure) {
        String detail = "transport failure: " + failure.getClass().getSimpleName();
        return detail.length() > MAX_DETAIL_LENGTH ? detail.substring(0, MAX_DETAIL_LENGTH) : detail;
    }

    public record ProbeOutcome(String result, Integer status, String detail) {
    }

    public record ProbeView(String name, String result, Integer status, String detail, Instant checkedAt) {
    }
}
