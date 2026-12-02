package com.cc01cc.p.xihe.cp.llm;

import java.util.UUID;

/**
 * Minimal run identity needed by LLM dispatch.
 *
 * <p>The transport module never loads the ChatRun entity. The owning chat slice supplies this
 * immutable snapshot through {@link LlmRunSnapshotPort}; all provider binding checks still run
 * against the live connection and credential lease.</p>
 */
public record LlmRunSnapshot(
        UUID id,
        String sessionId,
        String workspaceId,
        String userId,
        String providerConnectionId,
        Long connectionRevision) {
}
