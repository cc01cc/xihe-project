package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.mcp.McpProxyController.AccessContext;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.ResourceNamespaces;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import java.util.List;
import java.util.Map;

/** task-1264：tools/list 的 server 可见性求值（按 MCP grant 逐 server 判定）。 */
public final class McpProxyCatalogVisibility {

    private final McpProxyCatalog catalog;

    public McpProxyCatalogVisibility(McpProxyCatalog catalog) {
        this.catalog = catalog;
    }

    public Map<String, Boolean> visibleServers(
            String wsId, List<Map<String, Object>> tools, Map<String, String> mapping,
            String sessionId, AccessContext access, Map<String, Boolean> visible,
            PolicyContext initial) {
        PolicyContext context = initial;
        for (Map<String, Object> tool : tools) {
            Object name = tool.get("name");
            if (!(name instanceof String toolName)) {
                continue;
            }
            String serverId = mapping.get(toolName);
            if (serverId == null || visible.containsKey(serverId)) {
                continue;
            }
            if (ResourceNamespaces.isBuiltinMcpServerId(serverId)) {
                visible.put(serverId, true);
                continue;
            }
            List<String> resources = catalog.mcpGatewayResources(wsId, serverId);
            if (resources == null) {
                visible.put(serverId, false);
                continue;
            }
            if (resources.isEmpty()) {
                // No catalog row: not an external server resource, same as the call path.
                visible.put(serverId, true);
                continue;
            }
            if (context == null) {
                context = catalog.policy.loadContext(access.userId(), wsId, sessionId);
            }
            visible.put(serverId, catalog.policy.allowsResource(context, ToolFaceRegistry.ACTION_READ,
                    resources.get(0), sessionId, access.userId(), wsId, !access.internalService()));
        }
        return visible;
    }
}
