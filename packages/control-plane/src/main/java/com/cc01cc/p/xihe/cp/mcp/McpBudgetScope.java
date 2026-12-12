package com.cc01cc.p.xihe.cp.mcp;

import java.util.UUID;

public record McpBudgetScope(String kind, UUID scopeId, UUID workspaceId, UUID runId,
                             McpBudgetSessionPath path) {
    public McpBudgetSessionPath sessionPath(String override) {
        if (override != null) {
            return McpBudgetSessionPath.parse(override);
        }
        return path == null ? McpBudgetSessionPath.parse("") : path;
    }
}
