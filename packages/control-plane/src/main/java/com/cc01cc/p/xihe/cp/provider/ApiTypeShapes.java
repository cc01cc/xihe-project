package com.cc01cc.p.xihe.cp.provider;

import java.util.Map;

/**
 * Wire-shape families for API Types.
 *
 * <p>The registry ({@code api-input-types/api-input-types.json}) is the declaration of record: every
 * entry carries a {@code shape}. This class exists only for the static consumers that have no
 * registry handle (durable/response sanitizers). {@code ApiTypeShapesRegistryParityTest} asserts it
 * is identical to the declaration, so the two cannot drift silently.</p>
 *
 * <p>There are no aliases: D-1953 forbids compatibility layers before MVP, so a renamed id is
 * replaced outright. An id that is not in this map has no shape, and callers must fail closed.</p>
 */
public final class ApiTypeShapes {
    public static final String CHAT_COMPLETIONS = "chat-completions";
    public static final String ANTHROPIC_MESSAGES = "anthropic-messages";
    public static final String RESPONSES = "responses";
    public static final String DASHSCOPE_MULTIMODAL_EMBEDDING = "dashscope-multimodal-embedding";
    public static final String OPENAI_EMBEDDINGS = "openai-embeddings";

    private static final Map<String, String> SHAPES = Map.of(
            "openai-chat-completions", CHAT_COMPLETIONS,
            "anthropic-messages", ANTHROPIC_MESSAGES,
            "openai-responses", RESPONSES,
            "dashscope-multimodal-embedding", DASHSCOPE_MULTIMODAL_EMBEDDING,
            "openai-embeddings", OPENAI_EMBEDDINGS);

    private ApiTypeShapes() {
    }

    /** Shape for a registry id; {@code null} when the id is unknown. */
    public static String of(String apiTypeId) {
        return apiTypeId == null ? null : SHAPES.get(apiTypeId);
    }

    /** True for the shapes that carry native tool records (the three chat wire families). */
    public static boolean isNativeChat(String apiTypeId) {
        String shape = of(apiTypeId);
        return CHAT_COMPLETIONS.equals(shape)
                || ANTHROPIC_MESSAGES.equals(shape)
                || RESPONSES.equals(shape);
    }

    /** Registry ids only. Used by the parity test. */
    static Map<String, String> registryShapes() {
        return SHAPES;
    }
}
