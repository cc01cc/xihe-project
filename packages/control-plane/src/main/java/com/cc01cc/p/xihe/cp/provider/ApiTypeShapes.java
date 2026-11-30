package com.cc01cc.p.xihe.cp.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Wire-shape families for API Types.
 *
 * <p>The registry ({@code api-input-types/api-input-types.json}) is the declaration of record: every
 * entry carries a {@code shape} and chat entries carry a {@code wire} profile. This class exists
 * only for static consumers that have no registry handle (durable/response sanitizers), and reads
 * the same resource instead of maintaining a second id table.</p>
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

    private static final Map<String, String> SHAPES = loadShapes();

    private ApiTypeShapes() {
    }

    private static Map<String, String> loadShapes() {
        try (var input = new ClassPathResource("api-input-types/api-input-types.json").getInputStream()) {
            JsonNode root = new ObjectMapper().readTree(input);
            if (!root.isArray()) {
                throw new IllegalStateException("API Type registry must be a JSON array");
            }
            Map<String, String> loaded = new LinkedHashMap<>();
            for (JsonNode definition : root) {
                String id = definition.path("apiTypeId").asText("");
                String shape = definition.path("wire").path("renderer").asText(
                        definition.path("shape").asText(""));
                if (id.isBlank() || shape.isBlank() || loaded.put(id, shape) != null) {
                    throw new IllegalStateException("Invalid or duplicate API Type id/shape");
                }
            }
            return Map.copyOf(loaded);
        } catch (IOException | RuntimeException e) {
            throw new ExceptionInInitializerError(e);
        }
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
