package com.cc01cc.p.xihe.cp.mcp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Stdio tool merging and outbound header helpers for {@link McpProxyController}. */
final class McpProxyStdioToolsSupport {

    private static final Logger logger = LoggerFactory.getLogger(McpProxyController.class);

    private final McpProxyController owner;

    McpProxyStdioToolsSupport(McpProxyController owner) {
        this.owner = owner;
    }

    void mergeStdioServerTools(String wsId, String serverId, ResponseEntity<String> stdioResp,
                               Map<String, String> mapping, List<Map<String, Object>> allTools,
                               Set<String> seenNames) {
        if (!stdioResp.getStatusCode().is2xxSuccessful()) {
            int removed = 0;
            for (Iterator<Map.Entry<String, String>> it = mapping.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, String> entry = it.next();
                if (serverId.equals(entry.getValue())) {
                    it.remove();
                    removed++;
                }
            }
            logger.warn("Stdio tools/list failed, evicted stale mappings: wsId={} serverId={} status={} evicted={}",
                    wsId, serverId, stdioResp.getStatusCode().value(), removed);
            return;
        }
        List<Map<String, Object>> stdioTools = owner.extractToolsFromResponse(stdioResp.getBody());
        if (stdioTools == null) {
            return;
        }
        McpProxyCatalogService.StdioServerView policy =
                owner.catalogService.findStdioServer(wsId, serverId).orElse(null);
        String prefix = policy == null || policy.toolPrefix() == null ? "" : policy.toolPrefix();
        Set<String> allowed = policy == null || policy.toolAllowlist() == null
                ? null : Set.copyOf(policy.toolAllowlist());
        for (Map<String, Object> tool : stdioTools) {
            String backendName = (String) tool.get("name");
            if (backendName == null || backendName.isBlank()) {
                continue;
            }
            if (allowed != null && !allowed.contains(backendName)) {
                logger.debug("Tool '{}' from server '{}' is outside the catalog allowlist, skipped",
                        backendName, serverId);
                continue;
            }
            String name = prefix + backendName;
            if (!seenNames.contains(name)) {
                mapping.put(name, serverId);
                Map<String, Object> published = new HashMap<>(tool);
                published.put("name", name);
                allTools.add(published);
                seenNames.add(name);
            } else {
                logger.warn("Tool '{}' from server '{}' conflicts with another tool, skipped",
                        name, serverId);
            }
        }
    }
    static HttpHeaders stripOutboundPolicyHeaders(HttpHeaders headers) {
        boolean present = McpProxyController.OUTBOUND_POLICY_HEADERS.stream()
                .anyMatch(name -> headers.getFirst(name) != null);
        if (!present) {
            return headers;
        }
        HttpHeaders sanitized = new HttpHeaders();
        sanitized.addAll(headers);
        McpProxyController.OUTBOUND_POLICY_HEADERS.forEach(sanitized::remove);
        return sanitized;
    }
    String extractMethod(String body) {
        return owner.auth.extractMethod(body);
    }
    String extractToolName(String body) {
        return owner.auth.extractToolName(body);
    }
}
