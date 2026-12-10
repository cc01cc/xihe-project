package com.cc01cc.p.xihe.cp.auth;

import java.util.UUID;
import java.time.Instant;

/**
 * The identity a per-run credential stands for (task-1231, D-1953).
 *
 * <p>Before this existed the only agent-to-CP credential was one instance-wide secret whose
 * request principal was the anonymous string {@code internal-service}: every authenticated
 * request was authorised as "some internal caller" and the acting workspace / session came from
 * the request body. This record is what replaces that: a token now carries the run it was minted
 * for, and the filter can therefore hand the controller a caller that cannot be widened by the
 * body.</p>
 *
 * <p>{@code workspaceId} and {@code agentPrincipalId} are nullable on purpose: they mirror
 * {@code chat_runs}, where a workspaceless session and a principal-less run are both legal
 * (V145 / V92). {@code null} means "the run genuinely has no such context", never "unknown".</p>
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
     * claiming to be somebody else, which is exactly the hole task-1231 removes (before it, the
     * MCP face took the acting workspace and session straight from the request).</p>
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
