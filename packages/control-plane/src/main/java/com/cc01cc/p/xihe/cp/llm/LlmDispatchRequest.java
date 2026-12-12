package com.cc01cc.p.xihe.cp.llm;

import java.util.Base64;

public record LlmDispatchRequest(
        String runId,
        String apiTypeId,
        Integer apiTypeVersion,
        Long connectionRevision,
        String bodyBase64,
        String lease) {
    public byte[] bodyBytes() {
        if (bodyBase64 == null || bodyBase64.isBlank()) {
            return new byte[0];
        }
        return Base64.getDecoder().decode(bodyBase64);
    }
}
