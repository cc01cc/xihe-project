package com.cc01cc.p.xihe.cp.llm;

import java.util.Base64;

/**
 * Internal {@code POST /internal/v1/llm/dispatch} body (task-1201).
 *
 * <p>The rendered request travels as base64 so CP forwards the exact bytes the Agent produced and
 * never re-serializes them. {@code runId} is the identity carrier: it resolves the owning
 * session/workspace/user, the bound provider connection and its revision, and it is the correlation
 * key for the usage event and the audit row. {@code connectionRevision} is the caller's assertion
 * that CP re-checks against both the run binding and the live connection.</p>
 *
 * <p><b>Identity is one of two carriers (task-1284):</b> a run ({@code runId}) for the chat path, or
 * a connection-scoped credential lease ({@code lease}) for callers that hold no chat run — the judge
 * and the template probe. Run-bound embedding carries both; the lease path re-checks the lease through
 * {@code ProviderCredentialLeaseService.redeem} instead of a run lookup. {@code connectionRevision}
 * stays optional on the lease path because the lease itself already carries the connection binding.</p>
 */
public record LlmDispatchRequest(
        String runId,
        String apiTypeId,
        Integer apiTypeVersion,
        Long connectionRevision,
        String bodyBase64,
        String lease) {

    /** Back-compat constructor for the run-identity callers and their tests (task-1201/1252). */
    public LlmDispatchRequest(String runId, String apiTypeId, Integer apiTypeVersion,
                              Long connectionRevision, String bodyBase64) {
        this(runId, apiTypeId, apiTypeVersion, connectionRevision, bodyBase64, null);
    }

    public byte[] bodyBytes() {
        if (bodyBase64 == null || bodyBase64.isBlank()) {
            return new byte[0];
        }
        return Base64.getDecoder().decode(bodyBase64);
    }
}
