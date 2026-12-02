package com.cc01cc.p.xihe.cp.rag;

import java.util.UUID;

/**
 * Non-secret embedding profile consumed by the RAG data plane.
 *
 * <p>The provider/config layers resolve the concrete connection and own the credential lease;
 * RAG receives only the pinned partition identity and endpoint metadata it needs to build an
 * embedding request. This record is the public contract between those layers and RAG.</p>
 */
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
