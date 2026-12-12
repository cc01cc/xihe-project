package com.cc01cc.p.xihe.cp.chat;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class FingerprintPayloadNormalizer {
    static final List<String> VOLATILE_KEYS = List.of(
            "capturedAt",
            "createdAt",
            "updatedAt",
            "generatedAt",
            "timestamp",
            "startedAt",
            "finishedAt",
            "expiresAt",
            "lastUsedAt",
            "signedUrl",
            "runId",
            "requestId",
            "credentialLease");
    static final List<String> MEMORY_LAYER_COMPONENT_TYPES = List.of(
            "agent_memory", "workspace_tree", "agents_md_tree");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private FingerprintPayloadNormalizer() {}
    static Object normalize(Object payload) {
        if (payload == null) {
            return null;
        }
        if (payload instanceof JsonNode node) {
            return normalizeNode(node);
        }
        if (payload instanceof Map<?, ?> map) {
            Map<String, Object> normalized = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (VOLATILE_KEYS.contains(key)) {
                    continue;
                }
                normalized.put(key, normalize(entry.getValue()));
            }
            return normalized;
        }
        if (payload instanceof List<?> list) {
            List<Object> normalized = new ArrayList<>(list.size());
            for (Object item : list) {
                normalized.add(normalize(item));
            }
            return normalized;
        }
        return payload;
    }
    private static JsonNode normalizeNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isObject()) {
            ObjectNode copy = MAPPER.createObjectNode();
            node.properties().forEach(entry -> {
                if (!VOLATILE_KEYS.contains(entry.getKey())) {
                    copy.set(entry.getKey(), (JsonNode) normalizeNode(entry.getValue()));
                }
            });
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = MAPPER.createArrayNode();
            node.forEach(item -> copy.add((JsonNode) normalizeNode(item)));
            return copy;
        }
        return node;
    }
    static Map<String, Object> memorySources(Map<String, Object> componentSources,
                                             JsonNode templateSnapshot) {
        if (componentSources == null || componentSources.isEmpty()) {
            return Map.of();
        }
        JsonNode components = templateSnapshot == null ? null
                : templateSnapshot.path("template").path("components");
        Map<String, Object> selected = new LinkedHashMap<>();
        if (components == null || !components.isArray()) {
            componentSources.forEach((key, value) -> selected.put(key, normalize(value)));
            return selected;
        }
        for (JsonNode component : components) {
            String type = component.path("type").asText("");
            if (!MEMORY_LAYER_COMPONENT_TYPES.contains(type)) {
                continue;
            }
            String instanceId = component.path("instanceId").asText("");
            if (instanceId.isBlank() || !componentSources.containsKey(instanceId)) {
                continue;
            }
            selected.put(instanceId, normalize(componentSources.get(instanceId)));
        }
        return selected;
    }
}
