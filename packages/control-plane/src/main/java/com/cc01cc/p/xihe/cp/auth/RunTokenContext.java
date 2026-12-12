package com.cc01cc.p.xihe.cp.auth;

import java.util.UUID;
import java.time.Instant;

public record RunTokenContext(
        UUID tokenId,
        UUID runId,
        UUID sessionId,
        UUID workspaceId,
        UUID agentPrincipalId,
        String audience,
        long operations,
        Instant expiresAt) {
    public RunTokenContext(UUID tokenId, UUID runId, UUID sessionId,
                           UUID workspaceId, UUID agentPrincipalId) {
        this(tokenId, runId, sessionId, workspaceId, agentPrincipalId,
                RunLeaseCodec.AUDIENCE, RunLeaseOperations.ALL_RUN,
                Instant.now().plusSeconds(3600));
    }
    public boolean covers(String declaredWorkspaceId, String declaredSessionId) {
        if (declaredSessionId != null && !declaredSessionId.equals(sessionId.toString())) {
            return false;
        }
        return declaredWorkspaceId == null
                || (workspaceId != null && declaredWorkspaceId.equals(workspaceId.toString()));
    }
    public boolean allows(long requiredOperations) {
        return RunLeaseOperations.allows(operations, requiredOperations);
    }
    public boolean coversRun(String declaredRunId) {
        return declaredRunId == null || declaredRunId.equals(runId.toString());
    }
    public String workspaceText() {
        return workspaceId == null ? null : workspaceId.toString();
    }
}
