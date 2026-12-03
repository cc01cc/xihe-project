package com.cc01cc.p.xihe.cp.context;

import com.cc01cc.p.xihe.cp.context.service.ContextEventPayloadSafety;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContextEventPayloadSafetyEntityRefsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String WORKSPACE = "11111111-1111-1111-1111-111111111111";
    private static final String TASK = "22222222-2222-2222-2222-222222222222";
    private static final String RUN = "33333333-3333-3333-3333-333333333333";

    @Test
    void keepsOnlySafeEntityRefsAtTheDurableBoundary() {
        ObjectNode payload = payload("team_task_get");
        payload.set("entityRefs", MAPPER.valueToTree(List.of(
                Map.of("kind", "task", "id", TASK, "workspaceId", WORKSPACE, "label", "Fix login"),
                Map.of("kind", "file", "id", "src/secret.ts"),
                Map.of("kind", "decision", "id", "https://example.invalid"),
                Map.of("kind", "run", "id", RUN, "label", "Bearer abcdefghijklmnop"))));

        JsonNode safe = ContextEventPayloadSafety.sanitize("tool.result", payload, MAPPER);

        assertEquals(List.of(
                        Map.of("kind", "task", "id", TASK,
                                "workspaceId", WORKSPACE, "label", "Fix login"),
                        Map.of("kind", "run", "id", RUN)),
                MAPPER.convertValue(safe.get("entityRefs"), List.class));
        assertFalse(safe.toString().contains("src/secret.ts"));
        assertFalse(safe.toString().contains("example.invalid"));
        assertFalse(safe.toString().contains("Bearer"));
    }

    @Test
    void credentialResultsNeverCarryEntityRefs() {
        ObjectNode payload = payload("acquire_credential");
        payload.set("entityRefs", MAPPER.valueToTree(List.of(
                Map.of("kind", "session", "id", "44444444-4444-4444-4444-444444444444"))));

        JsonNode safe = ContextEventPayloadSafety.sanitize("tool.result", payload, MAPPER);

        assertFalse(safe.has("entityRefs"));
        assertEquals(ContextEventPayloadSafety.CREDENTIAL_RESULT_PLACEHOLDER,
                safe.path("result").asText());
    }

    @Test
    void unknownOnlyRefsLeaveTheOriginalBodyFallbackIntact() {
        ObjectNode payload = payload("write_file");
        payload.set("entityRefs", MAPPER.valueToTree(List.of(
                Map.of("kind", "file", "id", "src/secret.ts"))));
        payload.set("result", MAPPER.createObjectNode()
                .put(ContextEventPayloadSafety.TOOL_RESULT_PRESENTATION_MARKER,
                        ContextEventPayloadSafety.TOOL_RESULT_PRESENTATION_VERSION)
                .put("preview", "{\"refs\":4}")
                .put("truncated", false));

        JsonNode safe = ContextEventPayloadSafety.sanitize("tool.result", payload, MAPPER);

        assertFalse(safe.has("entityRefs"));
        assertEquals("{\"refs\":4}", safe.path("result").path("preview").asText());
        assertTrue(safe.path("result").path("preview").asText().contains("\"refs\":4"));
    }

    private static ObjectNode payload(String toolName) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("schemaVersion", 2);
        payload.put("toolCallId", "call-1");
        payload.put("toolName", toolName);
        payload.put("status", "completed");
        payload.put("result", "placeholder");
        return payload;
    }
}
