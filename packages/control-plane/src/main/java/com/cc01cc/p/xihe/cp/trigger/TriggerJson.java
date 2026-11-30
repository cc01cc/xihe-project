package com.cc01cc.p.xihe.cp.trigger;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

final class TriggerJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TriggerJson() {
    }

    static ObjectNode objectNode(JsonNode node) {
        return node != null && node.isObject()
                ? (ObjectNode) node.deepCopy()
                : MAPPER.createObjectNode();
    }

    static String write(JsonNode node) {
        try {
            return MAPPER.writeValueAsString(node == null ? MAPPER.createObjectNode() : node);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Trigger JSON could not be serialized", e);
        }
    }

    static ObjectNode readObject(String value) {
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
