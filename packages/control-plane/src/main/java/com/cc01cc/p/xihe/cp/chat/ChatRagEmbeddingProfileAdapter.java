package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.EmbeddingProfileService;
import com.cc01cc.p.xihe.cp.rag.RagEmbeddingProfile;
import com.cc01cc.p.xihe.cp.rag.RagEmbeddingProfilePort;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

/** Chat-owned adapter from the configured embedding profile to the RAG data-plane contract. */
@Component
public class ChatRagEmbeddingProfileAdapter implements RagEmbeddingProfilePort {

    private final EmbeddingProfileService profiles;

    public ChatRagEmbeddingProfileAdapter(EmbeddingProfileService profiles) {
        this.profiles = profiles;
    }

    @Override
    public RagEmbeddingProfile resolveForRag(UUID userId, UUID workspaceId) {
        return profileOf(profiles.resolve(userId, workspaceId));
    }

    @Override
    public EffectiveProfile effective(UUID userId, UUID workspaceId) {
        EmbeddingProfileService.EffectiveProfile effective =
                profiles.effectiveProfile(userId, workspaceId);
        if (effective.profile() == null) {
            return null;
        }
        return new EffectiveProfile(effective.profile().providerId(),
                effective.profile().connectionKey(), effective.profile().model(),
                effective.profileScope());
    }

    @Override
    public Map<String, Object> describe(UUID userId, UUID workspaceId) {
        return profiles.describe(profiles.resolve(userId, workspaceId));
    }

    @Override
    public String fixedModel() {
        return EmbeddingProfileService.FIXED_MODEL;
    }

    @Override
    public int fixedDimension() {
        return EmbeddingProfileService.FIXED_DIMENSION;
    }

    /** Shared mapping so the settings controller can keep its existing resolved-profile type. */
    public static RagEmbeddingProfile profileOf(EmbeddingProfileService.ResolvedProfile resolved) {
        return new RagEmbeddingProfile(
                resolved.workspaceId(),
                resolved.userId(),
                resolved.connectionOwnerType(),
                resolved.connectionOwnerId(),
                resolved.providerConnectionId(),
                resolved.providerId(),
                resolved.connectionKey(),
                resolved.connectionRevision(),
                resolved.apiTypeId(),
                resolved.apiTypeVersion(),
                resolved.modelId(),
                resolved.dimension(),
                resolved.profileScope(),
                resolved.connectionOwnerScope(),
                resolved.modelSource());
    }
}
