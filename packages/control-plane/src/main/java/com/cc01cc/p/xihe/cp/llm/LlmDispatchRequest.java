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
 */
public record LlmDispatchRequest(
        String runId,
        String apiTypeId,
        Integer apiTypeVersion,
        Long connectionRevision,
        String bodyBase64) {

    public byte[] bodyBytes() {
        if (bodyBase64 == null || bodyBase64.isBlank()) {
            return new byte[0];
        }
        return Base64.getDecoder().decode(bodyBase64);
    }
}
