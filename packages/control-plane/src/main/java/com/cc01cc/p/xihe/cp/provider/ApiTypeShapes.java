package com.cc01cc.p.xihe.cp.provider;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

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
    public static String of(String apiTypeId) {
        return apiTypeId == null ? null : SHAPES.get(apiTypeId);
    }
    public static boolean isNativeChat(String apiTypeId) {
        String shape = of(apiTypeId);
        return CHAT_COMPLETIONS.equals(shape)
                || ANTHROPIC_MESSAGES.equals(shape)
                || RESPONSES.equals(shape);
    }
    static Map<String, String> registryShapes() {
        return SHAPES;
    }
}
