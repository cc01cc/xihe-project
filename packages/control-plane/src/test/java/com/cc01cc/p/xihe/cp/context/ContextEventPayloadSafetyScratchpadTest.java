package com.cc01cc.p.xihe.cp.context;

import com.cc01cc.p.xihe.cp.context.entity.ContextEvent;
import com.cc01cc.p.xihe.cp.context.repository.ContextProjectionRepository;
import com.cc01cc.p.xihe.cp.context.service.ContextProjectionService;
import com.cc01cc.p.xihe.cp.context.service.ContextEventPayloadSafety;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.service.BranchPathService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ContextEventPayloadSafetyScratchpadTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PRIVATE_BODY = "PRIVATE-SCRATCHPAD-BODY-ALPHA";

    @Test
    void resultKeepsOnlyBodyDigestForExplicitNoteReads() {
        ObjectNode result = MAPPER.createObjectNode();
        result.put("id", "11111111-1111-1111-1111-111111111111");
        result.put("title", "private title");
        result.put("body", PRIVATE_BODY);
        result.put("revision", 2);
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("toolName", "scratchpad_read");
        payload.set("result", result);

        JsonNode safe = ContextEventPayloadSafety.sanitize("tool.result", payload, MAPPER);

        assertFalse(safe.toString().contains(PRIVATE_BODY));
        assertFalse(safe.toString().contains("private title"));
        assertEquals(ContextEventPayloadSafety.SCRATCHPAD_RESULT_PLACEHOLDER,
                safe.path("result").asText());
    }

    @Test
    void searchResultsNeverPersistAnyNoteBodies() {
        ObjectNode note = MAPPER.createObjectNode();
        note.put("id", "11111111-1111-1111-1111-111111111111");
        note.put("title", "private title");
        note.put("body", PRIVATE_BODY);
        ObjectNode result = MAPPER.createObjectNode();
        result.set("notes", MAPPER.createArrayNode().add(note));
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("toolName", "scratchpad_search");
        payload.set("result", result);

        JsonNode safe = ContextEventPayloadSafety.sanitize("tool.result", payload, MAPPER);

        assertFalse(safe.toString().contains(PRIVATE_BODY));
        assertFalse(safe.toString().contains("private title"));
        assertEquals(ContextEventPayloadSafety.SCRATCHPAD_RESULT_PLACEHOLDER,
                safe.path("result").asText());
    }

    @Test
    void toolRoleBodyIsReplacedWithWithheldMetadata() {
        ObjectNode message = MAPPER.createObjectNode();
        message.put("role", "tool");
        message.put("tool_name", "scratchpad_write");
        message.put("content", PRIVATE_BODY);
        ObjectNode payload = MAPPER.createObjectNode();
        payload.set("message", message);

        JsonNode safe = ContextEventPayloadSafety.sanitize("assistant.responded", payload, MAPPER);
        String durableContent = safe.path("message").path("content").asText();

        assertFalse(durableContent.contains(PRIVATE_BODY));
        assertEquals(ContextEventPayloadSafety.SCRATCHPAD_RESULT_PLACEHOLDER, durableContent);
    }

    @Test
    void toolCalledArgumentsNeverPersistScratchpadBodies() {
        ObjectNode arguments = MAPPER.createObjectNode();
        arguments.put("title", "private title");
        arguments.put("body", PRIVATE_BODY);
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("schemaVersion", 2);
        payload.put("toolCallId", "call-scratchpad");
        payload.put("toolName", "scratchpad_write");
        payload.set("arguments", arguments);

        JsonNode safe = ContextEventPayloadSafety.sanitize("tool.called", payload, MAPPER);

        assertFalse(safe.toString().contains(PRIVATE_BODY));
        assertFalse(safe.toString().contains("private title"));
        assertEquals("call-scratchpad", safe.path("toolCallId").asText());
        assertEquals("scratchpad_write", safe.path("toolName").asText());
        assertEquals(ContextEventPayloadSafety.SCRATCHPAD_ARGUMENTS_PLACEHOLDER,
                safe.path("arguments").asText());
    }

    @Test
    void legacyToolCalledInputNeverPersistsScratchpadBodies() {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("call_id", "call-legacy");
        payload.put("tool_name", "scratchpad_read");
        payload.set("tool_input", MAPPER.createObjectNode().put("noteId", "note-1")
                .put("body", PRIVATE_BODY));

        JsonNode safe = ContextEventPayloadSafety.sanitize("tool.called", payload, MAPPER);

        assertFalse(safe.toString().contains(PRIVATE_BODY));
        assertEquals("call-legacy", safe.path("call_id").asText());
        assertEquals(ContextEventPayloadSafety.SCRATCHPAD_ARGUMENTS_PLACEHOLDER,
                safe.path("tool_input").asText());
    }

    @Test
    void futureScratchpadFamilyIsCoveredWithoutASecondSanitizerEdit() {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("toolCallId", "call-share");
        payload.put("toolName", "scratchpad_share");
        payload.set("arguments", MAPPER.createObjectNode().put("body", PRIVATE_BODY));

        JsonNode safe = ContextEventPayloadSafety.sanitize("tool.called", payload, MAPPER);

        assertFalse(safe.toString().contains(PRIVATE_BODY));
        assertEquals(ContextEventPayloadSafety.SCRATCHPAD_ARGUMENTS_PLACEHOLDER,
                safe.path("arguments").asText());
    }

    @Test
    void ordinaryToolArgumentsStayIntact() {
        ObjectNode arguments = MAPPER.createObjectNode().put("path", "src/a.txt");
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("toolCallId", "call-read");
        payload.put("toolName", "read_file");
        payload.set("arguments", arguments);

        JsonNode safe = ContextEventPayloadSafety.sanitize("tool.called", payload, MAPPER);

        assertEquals("src/a.txt", safe.path("arguments").path("path").asText());
    }

    @Test
    void unknownToolCalledArgumentsChannelIsDropped() {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("toolCallId", "call-unknown");
        payload.put("toolName", "read_file");
        payload.put("argz", PRIVATE_BODY);

        JsonNode safe = ContextEventPayloadSafety.sanitize("tool.called", payload, MAPPER);

        assertFalse(safe.toString().contains(PRIVATE_BODY));
        assertFalse(safe.has("argz"));
    }

    /**
     * End to end on the durable path: the sanitizer is what {@code EventStoreService} applies
     * before insert, and the projection consumes the stored payload. A scratchpad body must
     * therefore be absent from both the row and the projected tool call.
     */
    @Test
    void durableRowAndProjectionNeverCarryTheScratchpadBody() throws Exception {
        var events = mock(EventStoreService.class);

        ObjectNode arguments = MAPPER.createObjectNode()
                .put("title", "private title")
                .put("body", PRIVATE_BODY);
        ObjectNode payload = MAPPER.createObjectNode()
                .put("schemaVersion", 2)
                .put("toolCallId", "call-durable")
                .put("toolName", "scratchpad_write");
        payload.set("arguments", arguments);

        JsonNode sanitized = ContextEventPayloadSafety.sanitize("tool.called", payload, MAPPER);
        assertFalse(sanitized.toString().contains(PRIVATE_BODY));

        var event = new ContextEvent("session", "ws", "user", "tool.called", 1L,
                MAPPER.writeValueAsString(sanitized));
        var projection = new ContextProjectionService(events,
                mock(ContextProjectionRepository.class), mock(BranchPathService.class), MAPPER);
        when(events.read("session", 0L, null)).thenReturn(List.of(event));

        JsonNode messages = projection.project("session", 0L, null).path("messages");
        assertFalse(messages.toString().contains(PRIVATE_BODY));
        JsonNode argumentsNode = messages.get(0).path("tool_calls").get(0).path("arguments");
        assertTrue(argumentsNode.toString()
                .contains(ContextEventPayloadSafety.SCRATCHPAD_ARGUMENTS_PLACEHOLDER));
        assertFalse(argumentsNode.toString().contains(PRIVATE_BODY));
        assertEquals("scratchpad_write", messages.get(0).path("tool_calls").get(0)
                .path("tool_name").asText());
    }

    @Test
    void unpairedScratchpadDeclarationDegradesToPlaceholderNotArguments() throws Exception {
        var events = mock(EventStoreService.class);
        ObjectNode payload = MAPPER.createObjectNode()
                .put("toolName", "scratchpad_write");
        payload.set("arguments", MAPPER.createObjectNode().put("body", PRIVATE_BODY));
        var event = new ContextEvent("session", "ws", "user", "tool.called", 1L,
                MAPPER.writeValueAsString(
                        ContextEventPayloadSafety.sanitize("tool.called", payload, MAPPER)));
        var projection = new ContextProjectionService(events,
                mock(ContextProjectionRepository.class), mock(BranchPathService.class), MAPPER);
        when(events.read("session", 0L, null)).thenReturn(List.of(event));

        String content = projection.project("session", 0L, null)
                .path("messages").get(0).path("content").asText();

        assertFalse(content.contains(PRIVATE_BODY));
        assertTrue(content.contains(ContextEventPayloadSafety.SCRATCHPAD_ARGUMENTS_PLACEHOLDER));
    }

}
