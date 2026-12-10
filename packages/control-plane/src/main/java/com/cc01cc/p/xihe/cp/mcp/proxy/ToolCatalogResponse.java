package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.mcp.SessionToolFaceFilter;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.MappingRefresh;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** task-2227: the `tools/list` result envelope, kept out of the catalogue's discovery logic. */
final class ToolCatalogResponse {

    private ToolCatalogResponse() {
    }

    static ResponseEntity<String> build(
            String body, List<Map<String, Object>> allTools, MappingRefresh refresh,
            SessionToolFaceFilter.Applied face, String sessionId,
            ToolCatalogMetadata.Reading catalog, AuditLogger audit, ObjectMapper json,
            JsonNode jsonRpcId) throws Exception {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tools", allTools);
        List<Map<String, Object>> diagnostics = new ArrayList<>(refresh.remoteDiagnostics());
        if (face != null && face.reading().truncated()) {
            diagnostics.add(face.reading().diagnostic());
        }
        if (!diagnostics.isEmpty()) {
            result.put("diagnostics", diagnostics);
        }
        result.put("catalog", catalog.diagnostic());
        if (face != null) {
            audit.record(sessionId, "tools/list", "tool_budget",
                    "count=" + face.reading().count() + " tokens=" + face.reading().tokens()
                            + " dropped=" + face.reading().dropped());
        }
        result.put("resultType", "complete");
        result.put("cacheScope", "private");
        result.put("ttlMs", 0);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("result", result);
        response.put("id", jsonRpcId);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(json.writeValueAsString(response));
    }
}
