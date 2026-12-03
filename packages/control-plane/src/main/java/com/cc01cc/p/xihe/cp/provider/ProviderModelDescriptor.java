package com.cc01cc.p.xihe.cp.provider;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Normalized model metadata retained from provider discovery. Unknown fields
 * stay absent; callers must not infer capabilities from a model name.
 */
public record ProviderModelDescriptor(
        String id,
        String displayName,
        Long contextWindow,
        Long maxOutputTokens,
        Boolean reasoning,
        List<String> modalities) {

    public ProviderModelDescriptor {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("model id is required");
        }
        displayName = displayName == null || displayName.isBlank() ? id : displayName;
        modalities = modalities == null ? List.of() : List.copyOf(modalities);
    }

    public static ProviderModelDescriptor manual(String id) {
        return new ProviderModelDescriptor(id, id, null, null, null, List.of());
    }

    public static ProviderModelDescriptor remote(JsonNode item) {
        String id = text(item, "id");
        if (id == null) {
            throw new IllegalArgumentException("remote model has no id");
        }
        JsonNode topProvider = item.path("top_provider");
        Long contextWindow = firstLong(item,
                "context_window", "context_length", "max_context_length", "max_input_tokens");
        Long maxOutputTokens = firstLong(item,
                "max_output_tokens", "max_completion_tokens");
        if (maxOutputTokens == null) {
            maxOutputTokens = firstLong(topProvider, "max_completion_tokens");
        }
        Boolean reasoning = firstBoolean(item, "reasoning");
        if (reasoning == null) {
            reasoning = firstBoolean(item.path("capabilities"), "reasoning");
        }
        return new ProviderModelDescriptor(
                id,
                firstText(item, "display_name", "name"),
                contextWindow,
                maxOutputTokens,
                reasoning,
                modalities(item));
    }

    private static List<String> modalities(JsonNode item) {
        JsonNode values = item.get("modalities");
        if (values == null || !values.isArray()) {
            values = item.get("input_modalities");
        }
        if (values == null || !values.isArray()) {
            values = item.path("architecture").get("input_modalities");
        }
        if (values == null || !values.isArray()) {
            return List.of();
        }
        List<String> modalities = new ArrayList<>();
        for (JsonNode value : values) {
            if (value.isTextual() && !value.asText().isBlank()) {
                modalities.add(value.asText());
            }
        }
        return modalities;
    }

    private static String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            String value = text(node, field);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() && !value.asText().isBlank()
                ? value.asText() : null;
    }

    private static Long firstLong(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode value = node.get(field);
            if (value != null && value.isIntegralNumber() && value.asLong() > 0) {
                return value.asLong();
            }
        }
        return null;
    }

    private static Boolean firstBoolean(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode value = node.get(field);
            if (value != null && value.isBoolean()) {
                return value.asBoolean();
            }
        }
        return null;
    }
}
