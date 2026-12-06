package com.cc01cc.p.xihe.cp.event;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

public final class TriggerJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TriggerJson() {
    }

    public static ObjectNode objectNode(JsonNode node) {
        return node != null && node.isObject()
                ? (ObjectNode) node.deepCopy()
                : MAPPER.createObjectNode();
    }

    public static String write(JsonNode node) {
        try {
            return MAPPER.writeValueAsString(node == null ? MAPPER.createObjectNode() : node);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Trigger JSON could not be serialized", e);
        }
    }

    public static ObjectNode readObject(String value) {
        if (value == null || value.isBlank()) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode node = MAPPER.readTree(value);
            if (!node.isObject()) {
                throw new IllegalArgumentException("Trigger JSON must be an object");
            }
            return (ObjectNode) node;
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Trigger JSON is invalid", e);
        }
    }

    /**
     * task-1913: the array counterpart of {@link #readObject} for bounded ref lists. A blank
     * value is the empty array; a non-array value is invalid (never silently coerced).
     */
    public static List<JsonNode> readArray(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = MAPPER.readTree(value);
            if (!node.isArray()) {
                throw new IllegalArgumentException("Trigger JSON must be an array");
            }
            ArrayNode array = (ArrayNode) node;
            return java.util.stream.StreamSupport.stream(array.spliterator(), false)
                    .map(item -> (JsonNode) item)
                    .toList();
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Trigger JSON is invalid", e);
        }
    }
}
