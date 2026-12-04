package com.cc01cc.p.xihe.cp.mcp;

import java.util.UUID;

/**
 * task-1866: the resolved budget scope used by the read face. The caller sends
 * {@code workspace|session|run}; the service maps it to the workspace the counters are keyed by
 * and to the session path/run id the resolver walks.
 */
public record McpBudgetScope(String kind, UUID scopeId, UUID workspaceId, UUID runId,
                             McpBudgetSessionPath path) {

    public McpBudgetSessionPath sessionPath(String override) {
        if (override != null) {
            return McpBudgetSessionPath.parse(override);
        }
        return path == null ? McpBudgetSessionPath.parse("") : path;
    }
}
