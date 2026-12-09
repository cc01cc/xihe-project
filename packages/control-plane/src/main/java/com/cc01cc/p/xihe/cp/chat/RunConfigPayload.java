package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * task-1860: projects the Run's frozen Session configuration onto the Agent wire shape.
 *
 * <p>This is a shape adapter, not a resolver: the input is already the effective document frozen
 * at admission ({@code values.<domain>.<key>.v}). It never merges layers, never re-clamps, and
 * never reads live configuration.</p>
 */
final class RunConfigPayload {

    private RunConfigPayload() {}

    /** Only the domains the Agent run actually consumes. */
    static Map<String, Object> project(JsonNode snapshot) {
        Map<String, Object> payload = new LinkedHashMap<>();
        ObjectNode values = JsonNodeFactory.instance.objectNode();
        if (snapshot != null && snapshot.path("values").isObject()) {
            snapshot.path("values").properties().forEach(entry -> {
                String key = entry.getKey();
                int dot = key.indexOf('.');
                if (dot <= 0) {
                    return;
                }
                String domain = key.substring(0, dot);
                if (!ChatController.AGENT_RUN_OVERRIDE_DOMAINS.contains(domain)) {
                    return;
                }
                if (!ConfigKeyRegistry.current().sessionSurface(domain, key.substring(dot + 1))) {
                    return;
                }
                String value = entry.getValue().path("v").asText("");
                if (value.isBlank()) {
                    return;
                }
                JsonNode existing = values.get(domain);
                ObjectNode domainValues = existing instanceof ObjectNode object
                        ? object : values.putObject(domain);
                domainValues.put(key.substring(dot + 1), value);
            });
        }
        payload.put("values", values);
        payload.put("digest", snapshot == null ? "" : snapshot.path("digest").asText(""));
        payload.put("boundsRevision",
                snapshot == null ? "" : snapshot.path("boundsRevision").asText(""));
        payload.put("capturedAt",
                snapshot == null ? "" : snapshot.path("capturedAt").asText(""));
        return payload;
    }
}
