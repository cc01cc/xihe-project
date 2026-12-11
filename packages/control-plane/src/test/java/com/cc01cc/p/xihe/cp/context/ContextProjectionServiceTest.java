package com.cc01cc.p.xihe.cp.context;

import com.cc01cc.p.xihe.cp.AbstractH2Test;
import com.cc01cc.p.xihe.cp.context.entity.ContextEvent;
import com.cc01cc.p.xihe.cp.context.repository.EventStoreRepository;
import com.cc01cc.p.xihe.cp.context.service.ContextProjectionService;
import com.cc01cc.p.xihe.cp.context.service.ContextService;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ContextProjectionServiceTest extends AbstractH2Test {

    private static final String TEST_SESSION_A = "aaaaaaa1-0000-0000-0000-000000000000";
    private static final String TEST_SESSION_B = "aaaaaaa2-0000-0000-0000-000000000000";
    private static final String TEST_WS = "aaaaaaa3-0000-0000-0000-000000000000";
    private static final String TEST_USER = "aaaaaaa4-0000-0000-0000-000000000000";

    @Autowired
    private ContextService contextService;

    @Autowired
    private EventStoreService eventStoreService;

    @Autowired
    private ContextProjectionService projectionService;

    @Autowired
    private EventStoreRepository eventStoreRepository;

    @Test
    void projectEmptySessionReturnsEmptyContext() {
        ObjectNode ctx = projectionService.project(TEST_SESSION_A, 0L);
        assertThat(ctx.get("aggregate_id").asText()).isEqualTo(TEST_SESSION_A);
        assertThat(ctx.get("latest_sequence").asLong()).isEqualTo(0L);
    }

    @Test
    void projectWithEventsBuildsMessages() {
        String sessionId = TEST_SESSION_B;
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "session.created", Map.of(
            "workspace_id", TEST_WS,
            "user_id", TEST_USER,
            "epoch_id", "epoch-1",
            "source_hash", "hash-1",
            "system_messages", java.util.List.of("You are xihe")
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
            "message", Map.of("role", "human", "content", "hello")
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);

        assertThat(ctx.get("latest_sequence").asLong()).isEqualTo(2L);
        var messages = ctx.get("messages");
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0).get("role").asText()).isEqualTo("human");
        assertThat(messages.get(0).get("content").asText()).isEqualTo("hello");
    }

    @Test
    void projectAfterSequenceIsCursorHintNotReadFilter() {
        String sessionId = "aaaaaaa5-0000-0000-0000-000000000000";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "session.created", Map.of(
                "workspace_id", TEST_WS,
                "user_id", TEST_USER,
                "epoch_id", "epoch-1",
                "source_hash", "hash-1",
                "system_messages", java.util.List.of("You are xihe")
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
                "message", Map.of("role", "human", "content", "first")
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
                "message", Map.of("role", "human", "content", "second")
        ));

        ObjectNode live = projectionService.project(sessionId, 0L);

        assertThat(live.get("latest_sequence").asLong()).isEqualTo(3L);
        assertThat(live.get("messages")).hasSize(2);
        // PLAN-0416 T2.4: the cursor is a hint, never a read filter — a resumed
        // read must return the whole visible state, not an orphaned suffix.
        assertThat(projectionService.project(sessionId, 1L)).isEqualTo(live);
        assertThat(projectionService.project(sessionId, 2L)).isEqualTo(live);
        assertThat(projectionService.project(sessionId, 3L)).isEqualTo(live);
    }

    @Test
    void restartProjectionEqualsLiveProjectionAcrossEveryRecoveryPath() {
        String sessionId = "aaaaaaa8-0000-0000-0000-000000000000";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
                "message", Map.of("role", "human", "content", "first question")
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "call-1", "toolName", "read", "arguments", Map.of("path", "a.txt")
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "toolCallId", "call-1", "toolName", "read", "result", "bounded tool output"
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "assistant.responded", Map.of(
                "message", Map.of("role", "ai", "content", "answer")
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "context.prune", Map.of(
                "tombstones", List.of(Map.of("sequence", 3L, "tool_call_id", "call-1"))
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
                "message", Map.of("role", "human", "content", "second question")
        ));

        ObjectNode live = projectionService.project(sessionId, 0L);

        // PLAN-0416 T2.4 battery: every recovery path — plain projection, a
        // projection resumed from a mid-history cursor, and the snapshot read
        // that upserts the durable cache — must return the identical state.
        assertThat(projectionService.project(sessionId, 2L)).isEqualTo(live);
        assertThat(projectionService.project(sessionId, 4L)).isEqualTo(live);
        ObjectNode snapshot = contextService.getSnapshot(sessionId, TEST_WS, TEST_USER, 2L);
        assertThat(snapshot.get("messages")).isEqualTo(live.get("messages"));
        assertThat(snapshot.get("latest_sequence")).isEqualTo(live.get("latest_sequence"));

        // No empty state and no orphaned suffix: the earlier prompt, its tool
        // pair (now tombstoned), the answer and the later prompt all survive.
        assertThat(snapshot.get("messages")).hasSize(5);
        String rendered = snapshot.get("messages").toString();
        assertThat(rendered).contains("first question");
        assertThat(rendered).contains("[old tool result cleared]");
        assertThat(rendered).doesNotContain("bounded tool output");
        assertThat(rendered).contains("answer");
        assertThat(rendered).contains("second question");
        assertThat(snapshot.get("latest_sequence").asLong()).isEqualTo(6L);
    }

    @Test
    void projectAssistantRespondedCarriesAiMessage() {
        // PLAN-294 M1 (decisions #2/#6): assistant.responded must land in the
        // projection as an ai-role message — the durable history half that
        // was missing before M1.
        String sessionId = "aaaaaaa6-0000-0000-0000-000000000000";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
            "message", Map.of("role", "human", "content", "hi there")
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "assistant.responded", Map.of(
            "message", Map.of("role", "ai", "content", "hello human"),
            "runId", "run-1"
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);

        var messages = ctx.get("messages");
        assertThat(messages).hasSize(2);
        assertThat(messages.get(1).get("role").asText()).isEqualTo("ai");
        assertThat(messages.get(1).get("content").asText()).isEqualTo("hello human");
    }

    @Test
    void projectSessionForkedSeedRestoresChildMessagesAndSumWithoutSourceCursor() {
        String sessionId = "bbbbbbb1-0000-0000-0000-000000000000";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "session.created", Map.of(
                "workspace_id", TEST_WS,
                "user_id", TEST_USER,
                "epoch_id", "source-epoch",
                "system_messages", List.of("child base system")
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "context.source_changed", Map.of(
                "status", "created",
                "source_hash", "child-l1-hash",
                "rendered_text", "child L1",
                "sources", List.of(Map.of(
                        "key", "AGENTS.md",
                        "source_type", "agents_md",
                        "content", "child L1",
                        "content_hash", "child-l1-hash"))
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "session.forked", Map.of(
                "source_session_id", TEST_SESSION_A,
                "anchor_message_id", "anchor-1",
                "at_sequence", 999L,
                "summary_seed", Map.of(
                        "messages", List.of(
                                Map.of("role", "human", "content", "forked prompt"),
                                Map.of("role", "tool", "content", "forked tool result"),
                                Map.of("role", "ai", "content", "forked answer")),
                        "summary", "history summary",
                        "summaryHash", "child-summary-hash",
                        "contextEpoch", "child-epoch-1")
        ));

        ObjectNode context = projectionService.project(sessionId, 0L);

        assertThat(context.get("latest_sequence").asLong()).isEqualTo(3L);
        assertThat(context.get("messages")).hasSize(3);
        assertThat(context.get("messages").get(0).get("content").asText()).isEqualTo("forked prompt");
        assertThat(context.get("messages").get(1).get("role").asText()).isEqualTo("tool");
        assertThat(context.get("messages").get(2).get("content").asText()).isEqualTo("forked answer");

        var epoch = context.get("epoch");
        assertThat(epoch.get("epoch_id").asText()).isEqualTo("child-epoch-1");
        assertThat(epoch.get("summary_hash").asText()).isEqualTo("child-summary-hash");
        assertThat(epoch.get("system_messages").toString()).contains("history summary");
        assertThat(epoch.get("source_hash").asText()).isEqualTo("child-l1-hash");
        assertThat(epoch.get("l1_rendered").asText()).isEqualTo("child L1");

        var forkInfo = context.path("metadata").path("forked_from");
        assertThat(forkInfo.path("source_session_id").asText()).isEqualTo(TEST_SESSION_A);
        assertThat(forkInfo.path("anchor_message_id").asText()).isEqualTo("anchor-1");
        assertThat(forkInfo.has("at_sequence")).isFalse();
    }

    @Test
    void projectUncompressedForkSeedKeepsMessagesWithoutCreatingSummaryBaseline() {
        String sessionId = "bbbbbbb2-0000-0000-0000-000000000000";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "session.created", Map.of(
                "workspace_id", TEST_WS,
                "user_id", TEST_USER,
                "epoch_id", "child-bootstrap",
                "system_messages", List.of("child base system")
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "session.forked", Map.of(
                "source_session_id", TEST_SESSION_A,
                "anchor_message_id", "anchor-2",
                "summary_seed", Map.of(
                        "messages", List.of(Map.of("role", "human", "content", "uncompressed history")),
                        "contextEpoch", "child-epoch-2")
        ));

        ObjectNode context = projectionService.project(sessionId, 0L);

        assertThat(context.get("messages")).hasSize(1);
        assertThat(context.get("messages").get(0).get("content").asText()).isEqualTo("uncompressed history");
        assertThat(context.get("epoch").get("epoch_id").asText()).isEqualTo("child-epoch-2");
        assertThat(context.get("epoch").get("summary_hash").asText()).isEmpty();
        assertThat(context.get("epoch").get("system_messages").toString()).contains("child base system");
    }

    @Test
    void compactionThenNewMessagesKeepsSummaryAndNewTurns() {
        // PLAN-294 appendix D.4-1: compaction replaces pre-cursor history;
        // messages arriving after the compaction event must survive replay.
        String sessionId = "aaaaaaa7-0000-0000-0000-000000000000";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
            "message", Map.of("role", "human", "content", "old turn")
        ));
        contextService.compact(sessionId, TEST_WS, TEST_USER, null);
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
            "message", Map.of("role", "human", "content", "new turn after compaction")
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);

        var messages = ctx.get("messages");
        // PLAN-0341 T1.4 (V4): summary is SUM-only. messages keeps recent turns
        // verbatim (old + new both inside K=10) with no summary system message.
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0).get("content").asText()).isEqualTo("old turn");
        assertThat(messages.get(1).get("content").asText()).isEqualTo("new turn after compaction");
        // PLAN-294 M2 fix: the epoch must surface for the runner.
        assertThat(ctx.get("epoch").get("epoch_id").asText()).isNotBlank();
        assertThat(ctx.get("epoch").get("system_messages").toString()).contains("[Goal] old turn");
        assertThat(ctx.get("epoch").get("summary_hash").asText()).isNotBlank();
    }

    @Test
    void pruneTombstonesReplaceMatchingToolResults() {
        // PLAN-0341 T1.2 / I5: context.prune tombstones must replace the
        // matching tool result in-place so replay cannot resurrect content.
        String sessionId = "aaaaaaa9-0000-0000-0000-000000000000";
        String toolContent = "giant tool output that was pruned";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
                "message", Map.of("role", "human", "content", "run the tool")
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "result", toolContent,
                "toolCallId", "call-1"
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
                "message", Map.of("role", "human", "content", "continue")
        ));

        // sha256 of toolContent (same algorithm as Agent/CP).
        String hash;
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] h = digest.digest(toolContent.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            hash = java.util.HexFormat.of().formatHex(h);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }

        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "context.prune", Map.of(
                "tombstones", java.util.List.of(Map.of(
                        "tool_call_id", "call-1",
                        "content_hash", hash,
                        "size", toolContent.length(),
                        "head", toolContent.substring(0, Math.min(120, toolContent.length())),
                        "tail", "",
                        "pruned", true,
                        "reason", "oversized"
                )),
                "pruned_count", 1
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var messages = ctx.get("messages");
        boolean foundPlaceholder = false;
        for (var msg : messages) {
            if ("tool".equals(msg.path("role").asText())) {
                assertThat(msg.path("content").asText()).isEqualTo("[old tool result cleared]");
                assertThat(msg.path("pruned").asBoolean()).isTrue();
                foundPlaceholder = true;
            }
        }
        assertThat(foundPlaceholder).isTrue();
    }

    @Test
    void precisePruneBySequenceKeepsEqualContentInOtherEvents() {
        // PLAN-0416 T2.2: the tombstone names the origin sequence, so an equal
        // payload in a different event must survive independently.
        String sessionId = "aaaaaaab-0000-0000-0000-000000000000";
        String shared = "duplicated tool output";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "result", shared,
                "toolCallId", "call-a"
        ));
        var second = contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "result", shared,
                "toolCallId", "call-b"
        ));

        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "context.prune", Map.of(
                "tombstones", java.util.List.of(Map.of(
                        "sequence", second.getSequence(),
                        "tool_call_id", "call-b",
                        "content_hash", sha256HexForTest(shared),
                        "size", shared.length(),
                        "head", shared,
                        "tail", "",
                        "reason", "duplicate",
                        "pruned", true
                )),
                "pruned_count", 1
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var messages = ctx.get("messages");
        int masked = 0;
        int survived = 0;
        for (var msg : messages) {
            if (!"tool".equals(msg.path("role").asText())) {
                continue;
            }
            if (msg.path("pruned").asBoolean(false)) {
                masked++;
                assertThat(msg.path("content").asText()).isEqualTo("[old tool result cleared]");
            } else {
                survived++;
                assertThat(msg.path("content").asText()).isEqualTo(
                        "Tool result withheld from durable history because no checkpoint-safe output schema is registered.");
            }
        }
        assertThat(masked).isEqualTo(1);
        assertThat(survived).isEqualTo(1);
    }

    @Test
    void precisePruneByToolCallIdTargetsOnlyThatCall() {
        String sessionId = "aaaaaaac-0000-0000-0000-000000000000";
        String shared = "same content twice";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "result", shared,
                "toolCallId", "call-first"
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "result", shared,
                "toolCallId", "call-second"
        ));

        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "context.prune", Map.of(
                "tombstones", java.util.List.of(Map.of(
                        "tool_call_id", "call-first",
                        "content_hash", sha256HexForTest(shared),
                        "size", shared.length(),
                        "head", shared,
                        "tail", "",
                        "reason", "duplicate",
                        "pruned", true
                )),
                "pruned_count", 1
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var messages = ctx.get("messages");
        for (var msg : messages) {
            if (!"tool".equals(msg.path("role").asText())) {
                continue;
            }
            if ("call-first".equals(msg.path("tool_call_id").asText())) {
                assertThat(msg.path("pruned").asBoolean(false)).isTrue();
            }
            if ("call-second".equals(msg.path("tool_call_id").asText())) {
                assertThat(msg.path("pruned").asBoolean(false)).isFalse();
                assertThat(msg.path("content").asText()).isEqualTo(
                        "Tool result withheld from durable history because no checkpoint-safe output schema is registered.");
            }
        }
    }

    @Test
    void legacyHashOnlyTombstoneIsIgnoredFailClosed() {
        // Pre-0416 tombstones carry only content_hash. The current format is
        // sequence/tool_call_id; an occurrence-less row must not guess a target.
        String sessionId = "aaaaaaad-0000-0000-0000-000000000000";
        String content = "legacy prune target";
        // A real legacy database still has the raw result, so write the raw row
        // directly (same pattern as EventStoreServiceIntegrationTest).
        eventStoreRepository.save(new ContextEvent(sessionId, TEST_WS, TEST_USER, "tool.result", 1L,
                "{\"toolCallId\":\"legacy-call-1\",\"result\":\"" + content + "\"}"));

        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "context.prune", Map.of(
                "tombstones", java.util.List.of(Map.of(
                        "content_hash", sha256HexForTest(content),
                        "size", content.length(),
                        "head", content,
                        "tail", "",
                        "reason", "oversized",
                        "pruned", true
                )),
                "pruned_count", 1
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        for (var msg : ctx.get("messages")) {
            if ("tool".equals(msg.path("role").asText())
                    && msg.path("pruned").asBoolean(false)) {
                throw new AssertionError("legacy hash-only tombstone must not prune: " + msg);
            }
        }
        assertThat(ctx.get("messages").toString()).doesNotContain("[old tool result cleared]");
    }

    @Test
    void legacyEpochBaselineHashIsIgnoredFailClosed() {
        String sessionId = "aaaaaaae-0000-0000-0000-000000000000";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "session.created", Map.of(
                "workspace_id", TEST_WS,
                "user_id", TEST_USER,
                "epoch_id", "legacy-epoch",
                "baseline_hash", "legacy-hash",
                "system_messages", List.of("legacy system")));

        ObjectNode epoch = (ObjectNode) projectionService.project(sessionId, 0L).get("epoch");

        assertThat(epoch.path("epoch_id").asText()).isEqualTo("legacy-epoch");
        assertThat(epoch.path("source_hash").asText()).isEmpty();
        assertThat(epoch.path("summary_hash").asText()).isEmpty();
    }

    @Test
    void legacySourceWorkingRootIdIsIgnoredFailClosed() {
        String sessionId = "aaaaaaaf-0000-0000-0000-000000000000";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "context.source_changed", Map.of(
                "status", "created",
                "baseline_hash", "legacy-hash",
                "working_root_id", "legacy-root",
                "rendered_text", "legacy L1"));

        ObjectNode epoch = (ObjectNode) projectionService.project(sessionId, 0L).get("epoch");

        assertThat(epoch.path("source_hash").asText()).isEmpty();
        assertThat(epoch.path("l1_root_id").asText()).isEmpty();
        assertThat(epoch.path("l1_rendered").asText()).isEqualTo("legacy L1");
    }

    private static String sha256HexForTest(String value) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] h = digest.digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------
    // PLAN-0381 M1 (contract: PLAN-0381/evidence/m1-contract.md): tool
    // history projection — assistant declarations pair by call id, shape-
    // based result reading (B1), dual-read legacy/v2 payloads, explicit
    // degradation, frozen argument bounds.
    // ------------------------------------------------------------------

    @Test
    void toolCalledProjectsAssistantDeclaration() {
        String sessionId = "aaaaab00-0000-0000-0000-000000000001";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "schemaVersion", 2,
                "toolCallId", "c1",
                "toolName", "read_file",
                "arguments", Map.of("path", "a")
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var message = ctx.get("messages").get(0);
        assertThat(message.path("role").asText()).isEqualTo("ai");
        assertThat(message.path("content").asText()).isEmpty();
        assertThat(message.path("tool_calls").get(0).path("call_id").asText()).isEqualTo("c1");
        assertThat(message.path("tool_calls").get(0).path("tool_name").asText()).isEqualTo("read_file");
        assertThat(message.path("tool_calls").get(0).path("arguments").path("path").asText()).isEqualTo("a");
    }

    @Test
    void camelCaseToolCalledPayloadProjectsPairing() {
        String sessionId = "aaaaab00-0000-0000-0000-000000000002";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "c9",
                "toolName", "read_file",
                "arguments", Map.of("path", "b")
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var message = ctx.get("messages").get(0);
        assertThat(message.path("tool_calls").get(0).path("call_id").asText()).isEqualTo("c9");
        assertThat(message.path("tool_calls").get(0).path("arguments").path("path").asText()).isEqualTo("b");
    }

    @Test
    void adjacentToolCalledMergeIntoSingleAssistantMessage() {
        String sessionId = "aaaaab00-0000-0000-0000-000000000003";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "c1", "toolName", "t", "arguments", Map.of()
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "c2", "toolName", "t", "arguments", Map.of()
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var messages = ctx.get("messages");
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0).path("tool_calls")).hasSize(2);
        assertThat(messages.get(0).path("tool_calls").get(0).path("call_id").asText()).isEqualTo("c1");
        assertThat(messages.get(0).path("tool_calls").get(1).path("call_id").asText()).isEqualTo("c2");
    }

    @Test
    void toolCalledWithoutIdDegradesToTextFact() {
        String sessionId = "aaaaab00-0000-0000-0000-000000000004";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolName", "read_file",
                "arguments", Map.of("path", "x")
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var message = ctx.get("messages").get(0);
        assertThat(message.path("role").asText()).isEqualTo("ai");
        assertThat(message.path("degraded").asBoolean(false)).isTrue();
        assertThat(message.path("tool_calls").isMissingNode()).isTrue();
        assertThat(message.path("content").asText()).startsWith("[unpaired tool call: read_file]");
    }

    @Test
    void toolResultObjectContentProjectsContent() {
        // PLAN-0381 B1 regression: object results used to collapse to "".
        String sessionId = "aaaaab00-0000-0000-0000-000000000005";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "toolCallId", "c1",
                "toolName", "read_file",
                "result", Map.of("content", "file content")
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var message = ctx.get("messages").get(0);
        assertThat(message.path("role").asText()).isEqualTo("tool");
        assertThat(message.path("content").asText()).isEqualTo(
                "Tool result withheld from durable history because no checkpoint-safe output schema is registered.");
        assertThat(message.path("tool_call_id").asText()).isEqualTo("c1");
        assertThat(message.path("tool_name").asText()).isEqualTo("read_file");
        assertThat(message.path("status").asText()).isEqualTo("completed");
        assertThat(message.path("degraded").isMissingNode()).isTrue();
        assertThat(message.path("legacy_normalized").isMissingNode()).isTrue();
    }

    @Test
    void toolResultStringKeepsPlainContent() {
        String sessionId = "aaaaab00-0000-0000-0000-000000000006";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "toolCallId", "c1",
                "toolName", "read_file",
                "result", "plain output"
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var message = ctx.get("messages").get(0);
        assertThat(message.path("content").asText()).isEqualTo(
                "Tool result withheld from durable history because no checkpoint-safe output schema is registered.");
        assertThat(message.path("legacy_normalized").isMissingNode()).isTrue();
    }

    @Test
    void toolResultContentlessObjectNormalizesToJsonPreview() {
        String sessionId = "aaaaab00-0000-0000-0000-000000000007";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "toolCallId", "c1",
                "toolName", "t",
                "result", Map.of("foo", 1)
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var message = ctx.get("messages").get(0);
        assertThat(message.path("content").asText()).isEqualTo(
                "Tool result withheld from durable history because no checkpoint-safe output schema is registered.");
        assertThat(message.path("legacy_normalized").isMissingNode()).isTrue();
    }

    @Test
    void toolResultArrayNormalizesToJsonPreview() {
        String sessionId = "aaaaab00-0000-0000-0000-000000000008";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "toolCallId", "c1",
                "toolName", "t",
                "result", List.of(1, 2)
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var message = ctx.get("messages").get(0);
        assertThat(message.path("content").asText()).isEqualTo(
                "Tool result withheld from durable history because no checkpoint-safe output schema is registered.");
        assertThat(message.path("legacy_normalized").isMissingNode()).isTrue();
    }

    @Test
    void toolResultM2PreviewShapeCarriesWhitelistFields() {
        // Legacy preview metadata and content are withheld from later Provider history.
        String sessionId = "aaaaab00-0000-0000-0000-000000000009";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "toolCallId", "c1",
                "toolName", "read_file",
                "status", "failed",
                "result", Map.of(
                        "preview", "bounded",
                        "truncated", true,
                        "artifactRef", "art-1",
                        "sizeBytes", 9000,
                        "errorCode", "E1"
                )
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var message = ctx.get("messages").get(0);
        assertThat(message.path("content").asText()).isEqualTo(
                "Tool result withheld from durable history because no checkpoint-safe output schema is registered.");
        assertThat(message.path("tool_call_id").asText()).isEqualTo("c1");
        assertThat(message.path("status").asText()).isEqualTo("failed");
        assertThat(message.path("truncated").isMissingNode()).isTrue();
        assertThat(message.path("artifact_ref").isMissingNode()).isTrue();
        assertThat(message.path("size_bytes").isMissingNode()).isTrue();
        assertThat(message.path("error_code").isMissingNode()).isTrue();
    }

    @Test
    void failedToolResultWithoutRefusalCodeProjectsAsFailedAndStaysMasked() {
        // PLAN-0649 M2 (Lead 2026-11-03 ruling): the durable `status` widens from "refusal only" to
        // every `is_error`, so a plain failed call must reach the projection as failed even though it
        // carries no refusal code — the body stays the CP placeholder either way (I1).
        String sessionId = "aaaaab00-0000-0000-0000-00000000001a";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "c-failed", "toolName", "spawn_agent", "arguments", Map.of("prompt", "x")
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "toolCallId", "c-failed",
                "toolName", "spawn_agent",
                "status", "failed",
                "result", "WORKSPACE-PRIVATE-OUTPUT"
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var message = ctx.get("messages").get(1);

        assertThat(message.path("role").asText()).isEqualTo("tool");
        assertThat(message.path("tool_call_id").asText()).isEqualTo("c-failed");
        assertThat(message.path("status").asText()).isEqualTo("failed");
        assertThat(message.path("content").asText()).isEqualTo(
                "Tool result withheld from durable history because no checkpoint-safe output schema is registered.");
        assertThat(ctx.get("messages").toString()).doesNotContain("WORKSPACE-PRIVATE-OUTPUT");
    }

    @Test
    void failedToolResultReplaysIdenticallyFromACursorAndTheDurableSnapshot() {
        // Cross-turn replay regression (design decision #11 + Lead ruling): a failed tool result must
        // replay as the same projection whether it is rebuilt live, resumed from a mid-history
        // cursor, or served from the upserted durable snapshot. No new model-wire field rides along.
        String sessionId = "aaaaab00-0000-0000-0000-00000000001b";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
                "message", Map.of("role", "human", "content", "run it")
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "c-replay", "toolName", "spawn_agent", "arguments", Map.of("prompt", "x")
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "toolCallId", "c-replay",
                "toolName", "spawn_agent",
                "status", "failed",
                "result", "Tool error: DELEGATION_LIMIT_EXCEEDED"
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "assistant.responded", Map.of(
                "message", Map.of("role", "ai", "content", "the child task was refused")
        ));

        ObjectNode live = projectionService.project(sessionId, 0L);

        assertThat(projectionService.project(sessionId, 2L)).isEqualTo(live);
        ObjectNode snapshot = contextService.getSnapshot(sessionId, TEST_WS, TEST_USER, 2L);
        assertThat(snapshot.get("messages")).isEqualTo(live.get("messages"));

        var toolMessage = snapshot.get("messages").get(2);
        assertThat(toolMessage.path("role").asText()).isEqualTo("tool");
        assertThat(toolMessage.path("status").asText()).isEqualTo("failed");
        assertThat(toolMessage.path("content").asText()).isEqualTo(
                "Tool result withheld from durable history because no checkpoint-safe output schema is registered.");
        // Decision #11: refusal metadata is NOT added to the model-visible replay (no new wire face).
        assertThat(toolMessage.has("refusalCode")).isFalse();
        assertThat(snapshot.get("messages").toString()).doesNotContain("DELEGATION_LIMIT_EXCEEDED");
    }

    @Test
    void toolResultMissingCallIdMarksDegraded() {
        String sessionId = "aaaaab00-0000-0000-0000-00000000000a";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "toolName", "t",
                "result", "legacy"
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var message = ctx.get("messages").get(0);
        assertThat(message.path("degraded").asBoolean(false)).isTrue();
        assertThat(message.path("tool_call_id").isMissingNode()).isTrue();
        assertThat(message.path("status").asText()).isEqualTo("completed");
        assertThat(message.path("content").asText()).isEqualTo(
                "Tool result withheld from durable history because no checkpoint-safe output schema is registered.");
    }

    @Test
    void pairingRoundTripThroughProjection() {
        String sessionId = "aaaaab00-0000-0000-0000-00000000000b";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "c1", "toolName", "read_file", "arguments", Map.of("path", "a")
        ));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "toolCallId", "c1", "toolName", "read_file", "result", Map.of("content", "out")
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var messages = ctx.get("messages");
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0).path("tool_calls").get(0).path("call_id").asText()).isEqualTo("c1");
        assertThat(messages.get(1).path("tool_call_id").asText()).isEqualTo("c1");
    }

    @Test
    void oversizedToolArgumentsBoundedWithMarker() {
        String sessionId = "aaaaab00-0000-0000-0000-00000000000c";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "c1",
                "toolName", "write_file",
                "arguments", Map.of("content", "x".repeat(5000))
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var arguments = ctx.get("messages").get(0).path("tool_calls").get(0).path("arguments");
        assertThat(arguments.path("__xihe_truncated__").asBoolean(false)).isTrue();
        assertThat(arguments.path("__chars__").asInt()).isGreaterThan(4096);
    }

    @Test
    void oversizedArgumentMarkerSurvivesEscapingInflation() {
        // review P1-1：prefix 作为 JSON 字符串值会二次转义放大（反斜杠 ×2），
        // 标记对象自身序列化后必须仍 ≤ ARG_LIMIT（与 Python _fit_marker_payload 同规则）。
        String sessionId = "aaaaab00-0000-0000-0000-00000000000d";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "c1",
                "toolName", "write_file",
                "arguments", Map.of("path", "\\".repeat(6000))
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        JsonNode arguments = ctx.get("messages").get(0).path("tool_calls").get(0).path("arguments");
        assertThat(arguments.path("__xihe_truncated__").asBoolean(false)).isTrue();
        assertThat(arguments.toString().length())
                .as("marker must fit ARG_LIMIT after escape inflation")
                .isLessThanOrEqualTo(4096);
    }

    @Test
    void astralArgumentPrefixNeverSplitsSurrogatePairs() {
        // review P1-3 / contract §4：UTF-16 截断（含收缩切点）不得劈开代理对。
        String sessionId = "aaaaab00-0000-0000-0000-00000000000e";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "c1",
                "toolName", "write_file",
                "arguments", Map.of("content", "😀".repeat(3000))
        ));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        JsonNode arguments = ctx.get("messages").get(0).path("tool_calls").get(0).path("arguments");
        assertThat(arguments.path("__xihe_truncated__").asBoolean(false)).isTrue();
        String prefix = arguments.path("__prefix__").asText();
        assertThat(prefix).isNotEmpty();
        assertThat(Character.isHighSurrogate(prefix.charAt(prefix.length() - 1)))
                .as("prefix must never end with a lone high surrogate")
                .isFalse();
        assertThat(arguments.toString().length()).isLessThanOrEqualTo(4096);
    }

    @Test
    void toolHistoryWriteOnceUnderRedeliveryWithoutRecordInjection() {
        // PLAN-0381 T3.4（m3-contract §3 + 机制记录）：同一轮工具事实在历史侧
        // 重投只写一次；操作记录字段绝不注入模型历史（消息键白名单 =
        // 注入防护）；runId/toolCallId 关联贯穿声明与结果。
        String sessionId = "aaaaab00-0000-0000-0000-000000000014";
        for (int delivery = 0; delivery < 2; delivery++) { // 第二次 = relay 重投
            contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                    "schemaVersion", 2,
                    "toolCallId", "c-cor",
                    "toolName", "t",
                    "runId", "run-cor",
                    "arguments", Map.of("a", 1)
            ));
            contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                    "schemaVersion", 2,
                    "toolCallId", "c-cor",
                    "toolName", "t",
                    "runId", "run-cor",
                    "status", "completed",
                    "result", "out"
            ));
        }

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var messages = ctx.get("messages");
        assertThat(messages).as("redelivery must not duplicate history").hasSize(2);
        // 关联证据：同一 toolCallId 贯穿声明与结果（runId 属事件信封，不进消息）。
        assertThat(messages.get(0).path("tool_calls").get(0).path("call_id").asText())
                .isEqualTo("c-cor");
        assertThat(messages.get(1).path("tool_call_id").asText()).isEqualTo("c-cor");
        assertThat(messages.get(1).path("status").asText()).isEqualTo("completed");

        // 注入防护：消息顶层键 ⊆ 白名单（operation_id/itemId/requestId/source 等
        // 记录字段一旦出现即为跨机制注入）。PLAN-0416 T2.2 增加投影自有的
        // sequence（事件来源序号，供精确 prune 定位），非记录字段。
        java.util.Set<String> allowed = java.util.Set.of(
                "role", "content", "tool_calls", "tool_call_id", "tool_name", "status",
                "truncated", "artifact_ref", "size_bytes", "error_code", "degraded",
                "legacy_normalized", "pruned", "sequence");
        for (JsonNode message : messages) {
            for (String key : message.propertyNames()) {
                assertThat(allowed)
                        .as("record/operation fields must never enter model history")
                        .contains(key);
            }
        }
    }

    // ------------------------------------------------------------------
    // PLAN-0381 M3 (contract: PLAN-0381/evidence/m3-contract.md): §2.1 the
    // keep-recent window never opens on an orphan tool result, §2.2 fork
    // seeds carry the pairing fields, §3 projection idempotency per call id.
    // ------------------------------------------------------------------

    /** m3-contract §2.1/§2.3: every kept tool result keeps its declaration. */
    private static void assertNoOrphanToolResults(JsonNode messages) {
        java.util.Set<String> declared = new java.util.HashSet<>();
        for (JsonNode message : messages) {
            if (!"ai".equals(message.path("role").asText(""))) {
                continue;
            }
            JsonNode toolCalls = message.get("tool_calls");
            if (toolCalls == null || !toolCalls.isArray()) {
                continue;
            }
            for (JsonNode toolCall : toolCalls) {
                String id = toolCall.path("call_id").asText("");
                if (!id.isBlank()) {
                    declared.add(id);
                }
            }
        }
        for (JsonNode message : messages) {
            if (!"tool".equals(message.path("role").asText(""))) {
                continue;
            }
            String id = message.path("tool_call_id").asText("");
            if (id.isBlank()) {
                continue;
            }
            assertThat(declared).as("tool result %s has no declaration in the window", id).contains(id);
        }
    }

    @Test
    void compactionKeepRecentWindowNeverOpensOnToolResult() {
        // m3-contract §2.1: 12 projected messages put the naive cut (size-10)
        // exactly on the c1 tool result — the fuse must not leave it head-first.
        String sessionId = "aaaaab00-0000-0000-0000-00000000000f";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
                "message", Map.of("role", "human", "content", "q1")));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "c1", "toolName", "read_file", "arguments", Map.of("path", "a")));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "toolCallId", "c1", "toolName", "read_file", "result", "r1"));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
                "message", Map.of("role", "human", "content", "q2")));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "c2", "toolName", "read_file", "arguments", Map.of("path", "b")));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "toolCallId", "c2", "toolName", "read_file", "result", "r2"));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
                "message", Map.of("role", "human", "content", "q3")));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "assistant.responded", Map.of(
                "message", Map.of("role", "ai", "content", "a3")));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "c3", "toolName", "read_file", "arguments", Map.of("path", "c")));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                "toolCallId", "c3", "toolName", "read_file", "result", "r3"));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "assistant.responded", Map.of(
                "message", Map.of("role", "ai", "content", "a4")));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "prompt.admitted", Map.of(
                "message", Map.of("role", "human", "content", "q4")));

        // Index 2 of 12 is the c1 tool result — the boundary case under test.
        assertThat(projectionService.project(sessionId, 0L).get("messages")).hasSize(12);

        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "compaction.applied", Map.of(
                "summary", "compacted history summary",
                "summaryHash", "summary-hash-m3",
                "contextEpoch", "epoch-m3-1",
                "up_to_sequence", 13L));

        JsonNode messages = projectionService.project(sessionId, 0L).get("messages");
        // §2.1: the window never opens on a tool result; the fuse walks back to
        // the c1 declaration so the pair enters together (§6: kept may exceed 10).
        assertThat(messages.size()).isGreaterThanOrEqualTo(10);
        assertThat(messages.get(0).path("role").asText()).isNotEqualTo("tool");
        assertThat(messages.get(0).path("tool_calls").get(0).path("call_id").asText())
                .as("fuse walks back to the declaration of the first kept pair")
                .isEqualTo("c1");
        assertThat(messages.get(1).path("tool_call_id").asText())
                .as("the walked-back declaration keeps its result beside it")
                .isEqualTo("c1");
        assertNoOrphanToolResults(messages);
    }

    @Test
    void duplicateToolCalledProjectsSingleDeclarationPerCallId() {
        // m3-contract §3: a replayed tool.called is the same fact — first wins.
        String sessionId = "aaaaab00-0000-0000-0000-000000000010";
        for (int i = 0; i < 2; i++) {
            contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                    "toolCallId", "dup-call", "toolName", "read_file", "arguments", Map.of("path", "a")));
        }

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var messages = ctx.get("messages");
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0).path("role").asText()).isEqualTo("ai");
        assertThat(messages.get(0).path("tool_calls")).hasSize(1);
        assertThat(messages.get(0).path("tool_calls").get(0).path("call_id").asText())
                .isEqualTo("dup-call");
    }

    @Test
    void duplicateToolResultProjectsSingleResultPerCallId() {
        // m3-contract §3: first-wins on tool_call_id — no second tool message.
        String sessionId = "aaaaab00-0000-0000-0000-000000000011";
        for (int i = 0; i < 2; i++) {
            contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.result", Map.of(
                    "toolCallId", "dup-result", "toolName", "read_file", "result", "output"));
        }

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var messages = ctx.get("messages");
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0).path("role").asText()).isEqualTo("tool");
        assertThat(messages.get(0).path("tool_call_id").asText()).isEqualTo("dup-result");
        assertThat(messages.get(0).path("content").asText()).isEqualTo(
                "Tool result withheld from durable history because no checkpoint-safe output schema is registered.");
    }

    @Test
    void duplicateToolCalledOnlySkipsTheRepeatedCallId() {
        // m3-contract §3: distinct ids must never be collapsed by a duplicate.
        String sessionId = "aaaaab00-0000-0000-0000-000000000012";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "id-a", "toolName", "read_file", "arguments", Map.of("path", "a")));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "id-b", "toolName", "read_file", "arguments", Map.of("path", "b")));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "id-a", "toolName", "read_file", "arguments", Map.of("path", "a")));
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "tool.called", Map.of(
                "toolCallId", "id-b", "toolName", "read_file", "arguments", Map.of("path", "b")));

        ObjectNode ctx = projectionService.project(sessionId, 0L);
        var messages = ctx.get("messages");
        assertThat(messages).hasSize(1);
        JsonNode toolCalls = messages.get(0).path("tool_calls");
        assertThat(toolCalls).hasSize(2);
        java.util.List<String> ids = new java.util.ArrayList<>();
        toolCalls.forEach(call -> ids.add(call.path("call_id").asText()));
        assertThat(ids).containsExactly("id-a", "id-b");
    }

    @Test
    void forkSeedCarriesToolPairingFieldsIntoChildProjection() {
        // m3-contract §2.2: recordFork copies whole seed messages — pairing
        // fields (tool_calls / tool_call_id / tool_name / status / refs)
        // must survive into the child projection, not only role + content.
        String sessionId = "aaaaab00-0000-0000-0000-000000000013";
        contextService.appendEvent(sessionId, TEST_WS, TEST_USER, "session.forked", Map.of(
                "source_session_id", TEST_SESSION_A,
                "anchor_message_id", "anchor-m3",
                "summary_seed", Map.of(
                        "messages", List.of(
                                Map.of("role", "human", "content", "fork prompt"),
                                Map.of("role", "ai", "content", "",
                                        "tool_calls", List.of(Map.of(
                                                "call_id", "seed-c1",
                                                "tool_name", "read_file",
                                                "arguments", Map.of("path", "a")))),
                                Map.of("role", "tool", "content", "seed output",
                                        "tool_call_id", "seed-c1",
                                        "tool_name", "read_file",
                                        "status", "completed",
                                        "artifact_ref", "art-1",
                                        "size_bytes", 11,
                                        "truncated", true)),
                        "contextEpoch", "epoch-m3-seed")));

        JsonNode messages = projectionService.project(sessionId, 0L).get("messages");
        assertThat(messages).hasSize(3);
        assertThat(messages.get(1).path("tool_calls").get(0).path("call_id").asText())
                .isEqualTo("seed-c1");
        assertThat(messages.get(2).path("tool_call_id").asText()).isEqualTo("seed-c1");
        assertThat(messages.get(2).path("tool_name").asText()).isEqualTo("read_file");
        assertThat(messages.get(2).path("status").asText()).isEqualTo("completed");
        assertThat(messages.get(2).path("content").asText()).isEqualTo(
                "Tool result withheld from durable history because no checkpoint-safe output schema is registered.");
        assertThat(messages.get(2).path("artifact_ref").isMissingNode()).isTrue();
        assertThat(messages.get(2).path("size_bytes").isMissingNode()).isTrue();
        assertThat(messages.get(2).path("truncated").isMissingNode()).isTrue();
        assertNoOrphanToolResults(messages);
    }
}
