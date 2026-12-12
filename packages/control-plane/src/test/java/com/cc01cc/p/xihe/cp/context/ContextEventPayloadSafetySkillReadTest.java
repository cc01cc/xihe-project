package com.cc01cc.p.xihe.cp.context;

import com.cc01cc.p.xihe.cp.context.service.ContextEventPayloadSafety;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContextEventPayloadSafetySkillReadTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String HEAD_MARKER = "SKILL-BODY-HEAD-MARKER ";
    private static final String TAIL_MARKER = " SKILL-BODY-TAIL-MARKER";
    private static final String BODY = HEAD_MARKER + "x".repeat(6_000) + TAIL_MARKER;
    private static JsonNode toolResult(JsonNode result) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("schemaVersion", 1);
        payload.put("toolName", "skill_read");
        payload.put("toolCallId", "call-1");
        payload.set("result", result);
        return ContextEventPayloadSafety.sanitize("tool.result", payload, MAPPER);
    }
    @Test
    void structuredContentBodyIsReducedToHashLengthAndPreview() throws Exception {
        ObjectNode result = MAPPER.createObjectNode();
        result.put("skillId", "11111111-1111-1111-1111-111111111111");
        result.put("body", BODY);
        JsonNode safe = toolResult(result);
        JsonNode metadata = safe.path("result");
        assertFalse(safe.toString().contains(TAIL_MARKER),
                "the tail of the body must not be persisted");
        assertFalse(safe.toString().contains("x".repeat(300)),
                "no long run of body text may survive the 256-character bound");
        assertTrue(metadata.path("preview").asText().startsWith(HEAD_MARKER));
        assertEquals(ContextEventPayloadSafety.SKILL_BODY_PREVIEW_CHARS,
                metadata.path("preview").asText().codePointCount(0,
                        metadata.path("preview").asText().length()));
        assertEquals(sha256Hex(BODY), metadata.path("contentHash").asText());
        assertEquals(BODY.getBytes(StandardCharsets.UTF_8).length, metadata.path("sizeBytes").asInt());
        assertTrue(metadata.path("truncated").asBoolean());
        assertEquals("call-1", safe.path("toolCallId").asText());
        assertEquals("skill_read", safe.path("toolName").asText());
    }
    @Test
    void plainStringBodyIsBoundedTheSameWay() throws Exception {
        JsonNode safe = toolResult(MAPPER.getNodeFactory().textNode(BODY));
        assertFalse(safe.toString().contains(TAIL_MARKER));
        assertEquals(sha256Hex(BODY), safe.path("result").path("contentHash").asText());
        assertTrue(safe.path("result").path("truncated").asBoolean());
    }
    @Test
    void toolRoleMessageKeepsOnlyTheBoundedDigest() throws Exception {
        ObjectNode message = MAPPER.createObjectNode();
        message.put("role", "tool");
        message.put("tool_name", "skill_read");
        message.put("content", BODY);
        ObjectNode payload = MAPPER.createObjectNode();
        payload.set("message", message);
        JsonNode safe = ContextEventPayloadSafety.sanitize("assistant.responded", payload, MAPPER);
        String content = safe.path("message").path("content").asText();
        assertFalse(content.contains(TAIL_MARKER));
        assertTrue(content.startsWith("[skill_read] body withheld from durable history"));
        assertTrue(content.contains(sha256Hex(BODY)));
        assertTrue(content.contains("sizeBytes=" + BODY.getBytes(StandardCharsets.UTF_8).length));
    }
    @Test
    void aShortBodyFitsEntirelyInThePreviewAndIsNotMarkedTruncated() {
        String shortBody = "small skill body";
        JsonNode safe = toolResult(MAPPER.getNodeFactory().textNode(shortBody));
        assertEquals(shortBody, safe.path("result").path("preview").asText());
        assertFalse(safe.path("result").path("truncated").asBoolean());
    }
    @Test
    void unmarkedLegacyBodyIsStillWithheld() {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("toolName", "read_file");
        payload.put("toolCallId", "call-2");
        payload.put("result", "file contents that must not persist");
        JsonNode safe = ContextEventPayloadSafety.sanitize("tool.result", payload, MAPPER);
        assertEquals(ContextEventPayloadSafety.UNSAFE_TOOL_RESULT_PLACEHOLDER,
                safe.path("result").asText());
        assertFalse(safe.toString().contains("must not persist"));
    }
    @Test
    void markedPresentationProjectionSurvivesAndIsRebounded() {
        ObjectNode result = MAPPER.createObjectNode();
        result.put(ContextEventPayloadSafety.TOOL_RESULT_PRESENTATION_MARKER,
                ContextEventPayloadSafety.TOOL_RESULT_PRESENTATION_VERSION);
        String preview = "line\n[truncated: first 3800 of 9000 chars]";
        result.put("preview", preview);
        result.put("truncated", true);
        result.put("sizeBytes", 120_000);
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("toolName", "read_file");
        payload.put("toolCallId", "call-3");
        payload.set("result", result);
        JsonNode safe = ContextEventPayloadSafety.sanitize("tool.result", payload, MAPPER);
        assertEquals(ContextEventPayloadSafety.TOOL_RESULT_PRESENTATION_VERSION,
                safe.path("result").path(ContextEventPayloadSafety.TOOL_RESULT_PRESENTATION_MARKER).asInt());
        assertEquals(preview, safe.path("result").path("preview").asText());
        assertTrue(safe.path("result").path("truncated").asBoolean());
        assertEquals(120_000, safe.path("result").path("sizeBytes").asInt());
    }
    @Test
    void oversizedMarkedPreviewIsCutAgainOnTheCpSide() {
        ObjectNode result = MAPPER.createObjectNode();
        result.put(ContextEventPayloadSafety.TOOL_RESULT_PRESENTATION_MARKER,
                ContextEventPayloadSafety.TOOL_RESULT_PRESENTATION_VERSION);
        String body = "z".repeat(ContextEventPayloadSafety.TOOL_RESULT_PREVIEW_CHARS + 2_000);
        result.put("preview", body);
        result.put("truncated", false);
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("toolName", "read_file");
        payload.put("toolCallId", "call-4");
        payload.set("result", result);
        JsonNode safe = ContextEventPayloadSafety.sanitize("tool.result", payload, MAPPER);
        assertTrue(safe.path("result").path("truncated").asBoolean());
        String preview = safe.path("result").path("preview").asText();
        assertTrue(preview.length() <= ContextEventPayloadSafety.TOOL_RESULT_PREVIEW_CHARS);
        assertTrue(preview.contains("[truncated: first "));
        assertFalse(preview.contains("z".repeat(ContextEventPayloadSafety.TOOL_RESULT_PREVIEW_CHARS + 1)));
    }
    private static String sha256Hex(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
