package com.cc01cc.p.xihe.cp.util;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public final class JacksonNodeExit {
    private static final ObjectMapper LOWERING = new ObjectMapper();
    private JacksonNodeExit() {}
    public static Object toDocument(ObjectMapper mapper, JsonNode node) {
        return node == null || node.isNull() ? null : mapper.convertValue(node, Object.class);
    }
    public static Object toDocument(JsonNode node) {
        return toDocument(LOWERING, node);
    }
}
