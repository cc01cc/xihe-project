package com.cc01cc.p.xihe.cp.provider;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Objects;

/**
 * Named capability profile resolved from the catalog. Capabilities are closed
 * by default; an explicit connection override is evidence-bearing and can only
 * exercise features on a native chat wire shape.
 */
public record ProviderCapabilityProfile(
        String id,
        boolean chat,
        boolean streaming,
        boolean tools,
        boolean vision,
        boolean embedding,
        String evidence) {

    public ProviderCapabilityProfile {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("capability profile id is required");
        }
        evidence = evidence == null ? "" : evidence;
    }

    public static ProviderCapabilityProfile resolve(
            ProviderCatalogService catalog,
            String providerId,
            String apiTypeId,
            int apiTypeVersion,
            ExplicitOverride override) {
        String shape = ApiTypeShapes.of(apiTypeId);
        boolean chat = ApiTypeShapes.isNativeChat(apiTypeId);
        boolean embedding = ApiTypeShapes.OPENAI_EMBEDDINGS.equals(shape)
                || ApiTypeShapes.DASHSCOPE_MULTIMODAL_EMBEDDING.equals(shape);
        boolean tools = chat && safely(() ->
                catalog.toolsSupported(providerId, apiTypeId, apiTypeVersion), false);
        boolean vision = chat && safely(() ->
                catalog.visionSupported(providerId, apiTypeId, apiTypeVersion), false);
        boolean streaming = safely(
                () -> supportsStreaming(catalog, providerId), false);
        String id = profileId(shape, chat, tools, embedding);
        String evidence = "provider-catalog:" + providerId + ":" + apiTypeId
                + "@" + apiTypeVersion + "#capability";
        return new ProviderCapabilityProfile(
                id, chat, streaming, tools, vision, embedding, evidence)
                .withOverride(override);
    }

    public ProviderCapabilityProfile withOverride(ExplicitOverride override) {
        if (override == null || !override.hasValues()) {
            return this;
        }
        if (override.evidence() == null || override.evidence().isBlank()) {
            throw new IllegalArgumentException(
                    "a connection capability override requires evidence");
        }
        boolean nextStreaming = override.streaming() == null ? streaming : override.streaming();
        boolean nextTools = override.tools() == null ? tools : override.tools();
        boolean nextVision = override.vision() == null ? vision : override.vision();
        if (nextTools && !chat) {
            throw new IllegalArgumentException(
                    "tools cannot be enabled on a non-chat API Type");
        }
        return new ProviderCapabilityProfile(
                capabilityId(id, nextTools) + "+connection-override",
                chat,
                nextStreaming,
                nextTools,
                nextVision,
                embedding,
                evidence + ";" + override.evidence());
    }

    private static String capabilityId(String current, boolean tools) {
        if (current.endsWith("-tools") || current.endsWith("-basic")) {
            return current.substring(0, current.lastIndexOf('-'))
                    + (tools ? "-tools" : "-basic");
        }
        return current;
    }

    private static boolean supportsStreaming(
            ProviderCatalogService catalog, String providerId) {
        JsonNode supports = catalog.require(providerId).path("supports");
        JsonNode streaming = supports.path("streaming");
        return streaming.isBoolean() && streaming.asBoolean();
    }

    private static String profileId(
            String shape, boolean chat, boolean tools, boolean embedding) {
        if (embedding) {
            return ApiTypeShapes.DASHSCOPE_MULTIMODAL_EMBEDDING.equals(shape)
                    ? "dashscope-embeddings" : "openai-embeddings";
        }
        if (!chat) {
            return "unsupported";
        }
        String family = switch (shape) {
            case ApiTypeShapes.ANTHROPIC_MESSAGES -> "anthropic-messages";
            case ApiTypeShapes.RESPONSES -> "openai-responses";
            default -> "openai-chat";
        };
        return family + (tools ? "-tools" : "-basic");
    }

    private static boolean safely(BooleanSupplier action, boolean fallback) {
        try {
            return action.getAsBoolean();
        } catch (RuntimeException missingCatalogEntry) {
            return fallback;
        }
    }

    @FunctionalInterface
    private interface BooleanSupplier {
        boolean getAsBoolean();
    }

    public record ExplicitOverride(
            Boolean streaming,
            Boolean tools,
            Boolean vision,
            String evidence) {

        public ExplicitOverride {
            Objects.requireNonNull(evidence, "evidence");
        }

        public boolean hasValues() {
            return streaming != null || tools != null || vision != null;
        }
    }
}
