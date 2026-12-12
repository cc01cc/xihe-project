package com.cc01cc.p.xihe.cp.context;

import com.cc01cc.p.xihe.cp.context.entity.ContextEvent;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class ContextProjectionServiceTest extends ContextProjectionServiceTestBase {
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
        assertThat(projectionService.project(sessionId, 2L)).isEqualTo(live);
        assertThat(projectionService.project(sessionId, 4L)).isEqualTo(live);
        ObjectNode snapshot = contextService.getSnapshot(sessionId, TEST_WS, TEST_USER, 2L);
        assertThat(snapshot.get("messages")).isEqualTo(live.get("messages"));
        assertThat(snapshot.get("latest_sequence")).isEqualTo(live.get("latest_sequence"));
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
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0).get("content").asText()).isEqualTo("old turn");
        assertThat(messages.get(1).get("content").asText()).isEqualTo("new turn after compaction");
        assertThat(ctx.get("epoch").get("epoch_id").asText()).isNotBlank();
        assertThat(ctx.get("epoch").get("system_messages").toString()).contains("[Goal] old turn");
        assertThat(ctx.get("epoch").get("summary_hash").asText()).isNotBlank();
    }

    @Test
    void pruneTombstonesReplaceMatchingToolResults() {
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
        String sessionId = "aaaaaaad-0000-0000-0000-000000000000";
        String content = "legacy prune target";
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
}
