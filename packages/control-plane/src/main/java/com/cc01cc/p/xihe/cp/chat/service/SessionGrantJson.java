package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** task-2207: the small JSON/identifier helpers shared by the Session grant service and controller. */
final class SessionGrantJson {

    private SessionGrantJson() {
    }

    static ObjectNode object(ObjectMapper json) {
        return json.createObjectNode();
    }

    static ArrayNode array(ObjectMapper json, List<?> values) {
        ArrayNode array = json.createArrayNode();
        if (values != null) {
            for (Object value : values) {
                if (value != null) {
                    array.add(String.valueOf(value));
                }
            }
        }
        return array;
    }

    static void putArrayOrNull(ObjectMapper json, ObjectNode node, String field, List<?> values) {
        if (values == null) {
            node.putNull(field);
        } else {
            node.set(field, array(json, values));
        }
    }

    static List<String> strings(JsonNode node) {
        if (node == null || node.isNull() || !node.isArray()) {
            return null;
        }
        List<String> values = new ArrayList<>();
        node.forEach(entry -> {
            if (entry.isTextual()) {
                values.add(entry.asText());
            }
        });
        return values;
    }

    static List<UUID> uuids(JsonNode node) {
        if (node == null || node.isNull() || !node.isArray()) {
            return null;
        }
        List<UUID> values = new ArrayList<>();
        node.forEach(entry -> {
            UUID id = uuidOrNull(entry.asText(""));
            if (id != null) {
                values.add(id);
            }
        });
        return values;
    }

    static List<String> texts(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(entry -> {
                if (entry.isTextual()) {
                    values.add(entry.asText());
                }
            });
        }
        return values;
    }

    static long parseRevision(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.startsWith("W/")) {
            value = value.substring(2);
        }
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1);
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException invalid) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "If-Match must be the grant revision");
        }
    }

    static UUID requireUuid(String value, String field) {
        UUID id = uuidOrNull(value);
        if (id == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " must be a uuid");
        }
        return id;
    }

    static UUID uuidOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }
}
