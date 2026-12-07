package com.cc01cc.p.xihe.cp.mcp.proxy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyConstants.OUTBOUND_POLICY_HEADERS;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.Map;
import com.cc01cc.p.xihe.cp.mcp.ToolNameRewriter;


/** task-1264：MCP 协议层纯函数（JSON-RPC 信封 / SSE 解包 / 协议版本协商）。 */
public final class McpProxyProtocol {

    private final ObjectMapper objectMapper;

    private static final Logger logger =
            LoggerFactory.getLogger(McpProxyProtocol.class);


    public McpProxyProtocol(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public String jsonRpcEnvelope(int status, String requestBody, String upstreamBody) {
        if (status < 200 || status >= 300 || upstreamBody == null || upstreamBody.isBlank()) {
            return upstreamBody;
        }
        try {
            JsonNode parsed = objectMapper.readTree(upstreamBody);
            if (!parsed.isObject() || parsed.has("jsonrpc")) {
                return upstreamBody;
            }
            ObjectNode result = (ObjectNode) parsed;
            if (!result.has("resultType")) {
                // Spec 2026-07-28: modern `Result.resultType` is required (servers MUST include it).
                result.put("resultType", "complete");
            }
            ObjectNode envelope = objectMapper.createObjectNode();
            envelope.put("jsonrpc", "2.0");
            envelope.set("id", objectMapper.valueToTree(readJsonRpcId(requestBody)));
            envelope.set("result", result);
            return envelope.toString();
        } catch (Exception e) {
            logger.debug("Remote MCP body is not a JSON result to envelope: {}", e.getMessage());
            return upstreamBody;
        }
    }

    public String unwrapSseToJson(String body) {
        if (body == null || body.isBlank()) {
            return body;
        }
        String candidate = null;
        StringBuilder eventData = new StringBuilder();
        boolean eventHasData = false;
        boolean sawSseField = false;
        boolean sawCompleteEvent = false;
        int lineStart = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c != '\n' && c != '\r') {
                continue;
            }
            String line = body.substring(lineStart, i);
            if (c == '\r' && i + 1 < body.length() && body.charAt(i + 1) == '\n') {
                i++;
            }
            lineStart = i + 1;
            if (line.isEmpty()) {
                sawCompleteEvent |= eventHasData;
                candidate = parseEventData(eventData, eventHasData, candidate);
                eventData.setLength(0);
                eventHasData = false;
                continue;
            }
            if (line.charAt(0) == ':') {
                sawSseField = true;
                continue;
            }
            int colon = line.indexOf(':');
            String field = colon < 0 ? line : line.substring(0, colon);
            String value = colon < 0 ? "" : line.substring(colon + 1);
            if (!value.isEmpty() && value.charAt(0) == ' ') {
                value = value.substring(1);
            }
            switch (field) {
                case "data" -> {
                    sawSseField = true;
                    if (eventHasData) {
                        eventData.append('\n');
                    }
                    eventData.append(value);
                    eventHasData = true;
                }
                case "event", "id", "retry" -> sawSseField = true;
                default -> {
                    // Unknown SSE fields are ignored by the EventSource processing model.
                }
            }
        }
        if (candidate == null) {
            if (sawSseField && sawCompleteEvent) {
                logger.warn("SSE response without a JSON-RPC result/error payload; returning raw body");
            } else {
                logger.debug("Response is not a complete SSE event; returning raw body");
            }
            return body;
        }
        return candidate;
    }

    private String parseEventData(StringBuilder eventData, boolean eventHasData, String candidate) {
        if (!eventHasData) {
            return candidate;
        }
        String payload = eventData.toString();
        if (payload.isBlank()) {
            return candidate;
        }
        try {
            JsonNode node = objectMapper.readTree(payload);
            if (node.isObject() && (node.has("result") || node.has("error"))) {
                return payload;
            }
        } catch (Exception e) {
            logger.debug("Ignoring non-JSON SSE event data: {}", e.getMessage());
        }
        return candidate;
    }

    public static void copyOutboundPolicyHeaders(HttpHeaders headers, HttpRequest.Builder builder) {
        for (String headerName : OUTBOUND_POLICY_HEADERS) {
            String value = headers.getFirst(headerName);
            if (value != null && !value.isBlank()) {
                builder.header(headerName, value);
            }
        }
    }

    /**
     * task-1736: web_fetch targets are a CP-owned policy axis. The header is
     * written only for that tool; every other tool gets no target list at all,
     * so Runtime's environment fallback cannot make a non-web tool inherit it.
     */
    public static void applyWebFetchTargetPolicy(
            HttpHeaders headers, String toolName, java.util.List<String> allowlist) {
        if (!"web_fetch".equals(toolName)) {
            return;
        }
        headers.set("X-Xihe-Web-Fetch-Allowed-Hosts", webFetchTargetHeader(allowlist == null
                ? "" : String.join(",", allowlist)));
    }

    /** Empty instance configuration must be explicit on the wire, not an omitted header. */
    public static String webFetchTargetHeader(String raw) {
        if (raw == null || raw.isBlank()) {
            return "none";
        }
        String normalized = String.join(",", java.util.Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .map(value -> value.toLowerCase(java.util.Locale.ROOT))
                .toList());
        return normalized.isEmpty() ? "none" : normalized;
    }

    public void copyDomainCorrelationHeaders(HttpHeaders headers, HttpRequest.Builder builder) {
        for (String headerName : List.of(
                "X-Tool-Call-Id", "X-Mcp-Invocation-Id", "X-Job-Id",
                "X-Request-Id", "X-Chat-Run-Id")) {
            String value = headers.getFirst(headerName);
            if (value != null && !value.isBlank()) {
                builder.header(headerName, value);
            }
        }
    }

    public static String backendFromIssued(String issuedName) {
        if (issuedName == null) {
            return null;
        }
        return new ToolNameRewriter().removePrefix(issuedName)[1];
    }

    public String normalizeRuntimeBody(String body, String protocolVersion, String buildVersion) {
        try {
            JsonNode parsed = objectMapper.readTree(body);
            if (!(parsed instanceof ObjectNode request)) {
                return body;
            }
            String method = request.path("method").asText();
            if ("initialize".equals(method) || "server/discover".equals(method)) {
                return body;
            }

            ObjectNode params = request.get("params") instanceof ObjectNode existing
                ? existing
                : objectMapper.createObjectNode();
            ObjectNode meta = params.get("_meta") instanceof ObjectNode existing
                ? existing
                : objectMapper.createObjectNode();
            if (!meta.has("io.modelcontextprotocol/protocolVersion")) {
                meta.put("io.modelcontextprotocol/protocolVersion", protocolVersion);
            }
            meta.set("io.modelcontextprotocol/clientInfo", objectMapper.valueToTree(
                Map.of("name", "xihe-cp-gateway", "version", buildVersion == null ? "unknown" : buildVersion)));
            meta.set("io.modelcontextprotocol/clientCapabilities", objectMapper.createObjectNode());
            params.set("_meta", meta);
            request.set("params", params);
            return objectMapper.writeValueAsString(request);
        } catch (Exception e) {
            logger.warn("Failed to normalize MCP request metadata: {}", e.getMessage());
            return body;
        }
    }

    public JsonNode readJsonRpcId(String body) {
        return readJsonRpcId(objectMapper, body);
    }

    public static JsonNode readJsonRpcId(ObjectMapper mapper, String body) {
        try {
            JsonNode id = mapper.readTree(body).get("id");
            if (id != null && !id.isNull() && !id.isMissingNode()) {
                return id;
            }
        } catch (Exception e) {
            logger.warn("Failed to read JSON-RPC id from request: {}", e.getMessage());
        }
        return mapper.getNodeFactory().numberNode(1);
    }

    public String extractProtocolVersion(String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            if ("initialize".equals(root.path("method").asText())) {
                String version = root.path("params").path("protocolVersion").asText();
                return version.isEmpty() ? null : version;
            }
            return null;
        } catch (Exception e) {
            logger.debug("Failed to extract protocol version: {}", e.getMessage());
            return null;
        }
    }

    public String negotiatedProtocolVersion(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return null;
        }
        try {
            JsonNode result = objectMapper.readTree(responseBody).path("result");
            JsonNode explicit = result.path("protocolVersion");
            if (explicit.isTextual() && !explicit.asText().isBlank()) {
                return explicit.asText();
            }
            JsonNode supported = result.path("supportedVersions");
            if (supported.isArray() && !supported.isEmpty()) {
                JsonNode newest = supported.get(0);
                if (newest.isTextual() && !newest.asText().isBlank()) {
                    return newest.asText();
                }
            }
            return null;
        } catch (Exception e) {
            logger.debug("Failed to read negotiated protocol version: {}", e.getMessage());
            return null;
        }
    }
}
