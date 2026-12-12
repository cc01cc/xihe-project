package com.cc01cc.p.xihe.cp.rag;

import java.util.UUID;

public record RagEmbeddingProfile(
        UUID workspaceId,
        UUID userId,
        String connectionOwnerType,
        String connectionOwnerId,
        String providerConnectionId,
        String providerId,
        String connectionKey,
        long connectionRevision,
        String apiTypeId,
        int apiTypeVersion,
        String modelId,
        int dimension,
        String profileScope,
        String connectionOwnerScope,
        String modelSource) {
}
