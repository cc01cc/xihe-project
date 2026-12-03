package com.cc01cc.p.xihe.cp.tool;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/** JSON adapter for the fail-closed {@link ToolResultEntityRefs} normalizer. */
public final class ToolEntityRefsJson {

    private ToolEntityRefsJson() {
    }

    public static List<Map<String, Object>> normalize(
            JsonNode raw, String workspaceId, ObjectMapper mapper) {
        if (raw == null || !raw.isArray()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> values = mapper.convertValue(
                    raw, new TypeReference<List<Map<String, Object>>>() { });
            return ToolResultEntityRefs.toWire(
                    ToolResultEntityRefs.normalizeExplicit(values, workspaceId));
        } catch (IllegalArgumentException ignored) {
            return List.of();
        }
    }

    public static void copySafe(
            JsonNode raw, ObjectNode target, String workspaceId, ObjectMapper mapper) {
        List<Map<String, Object>> refs = normalize(raw, workspaceId, mapper);
        if (!refs.isEmpty()) {
            target.set(ToolResultEntityRefs.KEY, mapper.valueToTree(refs));
        }
    }
}
