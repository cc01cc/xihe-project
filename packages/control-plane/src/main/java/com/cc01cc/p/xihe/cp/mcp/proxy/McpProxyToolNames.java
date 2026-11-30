package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.mcp.McpProxyCatalogService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Prefix translation for instance-managed stdio MCP tools. */
final class McpProxyToolNames {

    private McpProxyToolNames() {}

    static String backendName(
            McpProxyCatalogService.StdioServerView server, String issuedName) {
        String prefix = server == null ? null : server.toolPrefix();
        if (prefix == null || prefix.isBlank() || issuedName == null
                || !issuedName.startsWith(prefix)) {
            return issuedName;
        }
        String backend = issuedName.substring(prefix.length());
        return backend.isBlank() ? issuedName : backend;
    }

    static String rewriteStdioToolName(
            ObjectMapper json, McpProxyCatalogService.StdioServerView server, String body) {
        if (server == null || server.toolPrefix() == null || body == null) {
            return body;
        }
        try {
            JsonNode root = json.readTree(body);
            if (!(root instanceof ObjectNode rootObject)) {
                return body;
            }
            JsonNode params = rootObject.get("params");
            if (!(params instanceof ObjectNode paramsObject)) {
                return body;
            }
            String issued = paramsObject.path("name").asText(null);
            if (issued == null) {
                return body;
            }
            paramsObject.put("name", backendName(server, issued));
            return json.writeValueAsString(rootObject);
        } catch (Exception invalidJson) {
            return body;
        }
    }
}
