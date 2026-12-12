package com.cc01cc.p.xihe.cp.llm;

import java.util.UUID;

public record LlmRunSnapshot(
        UUID id,
        String sessionId,
        String workspaceId,
        String userId,
        String providerConnectionId,
        Long connectionRevision) {
}
