package com.cc01cc.p.xihe.cp.context;

import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import com.cc01cc.p.xihe.cp.context.entity.ContextEvent;
import com.cc01cc.p.xihe.cp.context.repository.ContextProjectionRepository;
import com.cc01cc.p.xihe.cp.context.service.ContextProjectionService;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A row in an unrecognised format is ignored, never guessed into the current projection. */
class ContextLegacyFormatRejectionTest {
    private final ObjectMapper json = new ObjectMapper();
    private final EventStoreService events = mock(EventStoreService.class);
    private final ContextProjectionService projector = new ContextProjectionService(events,
            mock(ContextProjectionRepository.class), mock(BranchPathService.class), json);
    private long sequence;

    @Test
    void legacyEpochBaselineHashIsIgnored() throws Exception {
        when(events.read("session", 0L, null)).thenReturn(List.of(event("session.created", Map.of(
                "workspace_id", "ws",
                "user_id", "user",
                "epoch_id", "legacy-epoch",
                "baseline_hash", "legacy-hash",
                "system_messages", List.of("legacy system")))));

        ObjectNode epoch = (ObjectNode) projector.project("session", 0L, null).get("epoch");

        assertEquals("legacy-epoch", epoch.path("epoch_id").asText());
        assertTrue(epoch.path("source_hash").asText().isEmpty());
        assertTrue(epoch.path("summary_hash").asText().isEmpty());
    }

    @Test
    void legacySourceWorkingRootIdIsIgnored() throws Exception {
        when(events.read("session", 0L, null)).thenReturn(List.of(event("context.source_changed", Map.of(
                "status", "created",
                "baseline_hash", "legacy-hash",
                "working_root_id", "legacy-root",
                "rendered_text", "legacy L1"))));

        ObjectNode epoch = (ObjectNode) projector.project("session", 0L, null).get("epoch");

        assertTrue(epoch.path("source_hash").asText().isEmpty());
        assertTrue(epoch.path("l1_root_id").asText().isEmpty());
        assertEquals("legacy L1", epoch.path("l1_rendered").asText());
    }

    @Test
    void legacyHashOnlyTombstoneIsIgnored() throws Exception {
        var input = new ArrayList<ContextEvent>();
        input.add(event("tool.result", Map.of("toolCallId", "legacy-call", "result", "legacy target")));
        input.add(event("context.prune", Map.of("tombstones", List.of(Map.of(
                "content_hash", "a".repeat(64))))));
        when(events.read("session", 0L, null)).thenReturn(input);

        var messages = projector.project("session", 0L, null).path("messages");

        assertEquals(1, messages.size());
        assertFalse(messages.get(0).path("pruned").asBoolean(false));
        assertFalse(messages.toString().contains("[old tool result cleared]"));
    }

    @Test
    void preciseTombstoneStillPrunes() throws Exception {
        var input = new ArrayList<ContextEvent>();
        ContextEvent result = event("tool.result", Map.of("toolCallId", "call", "result", "target"));
        input.add(result);
        input.add(event("context.prune", Map.of("tombstones", List.of(Map.of(
                "sequence", result.getSequence(), "tool_call_id", "call")))));
        when(events.read("session", 0L, null)).thenReturn(input);

        var messages = projector.project("session", 0L, null).path("messages");

        assertEquals(1, messages.size());
        assertTrue(messages.get(0).path("pruned").asBoolean(false));
        assertEquals("[old tool result cleared]", messages.get(0).path("content").asText());
    }

    private ContextEvent event(String type, Object payload) throws Exception {
        return new ContextEvent("session", "ws", "user", type, ++sequence,
                json.writeValueAsString(payload));
    }
}
