package com.cc01cc.p.xihe.cp.rag;

import java.util.Map;
import java.util.UUID;

/** Resolves the effective, non-secret embedding profile for a caller. */
public interface RagEmbeddingProfilePort {

    RagEmbeddingProfile resolveForRag(UUID userId, UUID workspaceId);

    EffectiveProfile effective(UUID userId, UUID workspaceId);

    Map<String, Object> describe(UUID userId, UUID workspaceId);

    String fixedModel();

    int fixedDimension();

    record EffectiveProfile(String providerId, String connectionKey, String model, String profileScope) {
    }
}
