package com.cc01cc.p.xihe.cp.event;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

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
        } catch (JsonProcessingException e) {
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
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Trigger JSON is invalid", e);
        }
    }
}
