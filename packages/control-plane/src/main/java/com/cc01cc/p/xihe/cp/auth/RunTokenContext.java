package com.cc01cc.p.xihe.cp.auth;

import java.util.UUID;
import java.time.Instant;

/**
 * The identity a per-run credential stands for.
 *
 * <p>A token carries the run it was minted for, so the filter hands the controller a caller that
 * cannot be widened by the request body: the acting workspace and session come from the signed
 * context, never from what the caller declares. A single instance-wide secret would make every
 * request "some internal caller" and force the scope to be read from the body.</p>
 *
 * <p>{@code workspaceId} and {@code agentPrincipalId} are nullable on purpose: they mirror
 * {@code chat_runs}, where a workspaceless session and a principal-less run are both legal.
 * {@code null} means "the run genuinely has no such context", never "unknown".</p>
 */
public record RunTokenContext(
        UUID tokenId,
        UUID runId,
        UUID sessionId,
        UUID workspaceId,
        UUID agentPrincipalId,
        String audience,
        long operations,
        Instant expiresAt) {

    /**
     * Test/fixture constructor for call sites outside the auth slice that only
     * need the identity projection. It is never used to authenticate a request;
     * issued credentials always carry the signed audience/ops/expiry values.
     */
    public RunTokenContext(UUID tokenId, UUID runId, UUID sessionId,
                           UUID workspaceId, UUID agentPrincipalId) {
        this(tokenId, runId, sessionId, workspaceId, agentPrincipalId,
                RunLeaseCodec.AUDIENCE, RunLeaseOperations.ALL_RUN,
                Instant.now().plusSeconds(3600));
    }

    /**
     * Does this credential cover the context the request declares?
     *
     * <p>Absent declarations are covered by definition — a caller that names nothing acts inside
     * the token's scope. A declaration that contradicts the token is not: that is the caller
     * claiming to be somebody else, which the run context exists to prevent.</p>
     */
    public boolean covers(String declaredWorkspaceId, String declaredSessionId) {
        if (declaredSessionId != null && !declaredSessionId.equals(sessionId.toString())) {
            return false;
        }
        return declaredWorkspaceId == null
                || (workspaceId != null && declaredWorkspaceId.equals(workspaceId.toString()));
    }

    /** Does the signed mask cover every bit the target surface requires? */
    public boolean allows(long requiredOperations) {
        return RunLeaseOperations.allows(operations, requiredOperations);
    }

    /** The run id is part of the token row, so a contradiction is never covered. */
    public boolean coversRun(String declaredRunId) {
        return declaredRunId == null || declaredRunId.equals(runId.toString());
    }

    /** The workspace a run-scoped request must use, as the controller expects it: text or absent. */
    public String workspaceText() {
        return workspaceId == null ? null : workspaceId.toString();
    }
}
