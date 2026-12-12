package com.cc01cc.p.xihe.cp.context.service;

import com.cc01cc.p.xihe.cp.context.entity.ContextEvent;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Extracted helpers. */
final class ContextServiceSupport {
    private static final Logger logger = LoggerFactory.getLogger(ContextService.class);
    private final ContextService owner;
    private final EventStoreService eventStoreService;
    private final ContextProjectionService projectionService;
    private final ObjectMapper objectMapper;
    private final CompactionNoticePort compactionNotice;

    ContextServiceSupport(ContextService owner, EventStoreService eventStoreService,
                          ContextProjectionService projectionService, ObjectMapper objectMapper,
                          CompactionNoticePort compactionNotice) {
        this.owner = owner;
        this.eventStoreService = eventStoreService;
        this.projectionService = projectionService;
        this.objectMapper = objectMapper;
        this.compactionNotice = compactionNotice;
    }
    long resolveWindowTokens(String sessionId, ContextService.BranchScope scope, Long configuredMaxInputTokens) {
        if (configuredMaxInputTokens != null && configuredMaxInputTokens > 0) {
            return configuredMaxInputTokens;
        }
        tools.jackson.databind.JsonNode usage = latestUsage(sessionId, scope.visibility());
        if (usage != null) {
            long window = usage.path("usage").path("windowTokens").asLong(
                    usage.path("windowTokens").asLong(0));
            if (window > 0) {
                return window;
            }
        }
        return 128_000L;
    }
    tools.jackson.databind.JsonNode latestCompaction(
            String sessionId, com.cc01cc.p.xihe.cp.chat.service.BranchPathService.BranchVisibility visibility) {
        return latestCompaction(sessionId, visibility, Long.MAX_VALUE);
    }
    tools.jackson.databind.JsonNode latestCompaction(
            String sessionId,
            com.cc01cc.p.xihe.cp.chat.service.BranchPathService.BranchVisibility visibility,
            long upperBound) {
        List<com.cc01cc.p.xihe.cp.context.entity.ContextEvent> events =
                eventStoreService.read(sessionId, 0L, visibility);
        for (int i = events.size() - 1; i >= 0; i--) {
            com.cc01cc.p.xihe.cp.context.entity.ContextEvent e = events.get(i);
            if (e.getSequence() > upperBound) {
                continue;
            }
            if ("compaction.applied".equals(e.getEventType())
                    || "compaction.manual_applied".equals(e.getEventType())) {
                try {
                    return objectMapper.readTree(e.getPayload());
                } catch (Exception ex) {
                    ContextService.logger.warn("[LIFECYCLE] service=cp event=compaction_payload_parse_failed sessionId={}", sessionId);
                    return null;
                }
            }
            if ("session.forked".equals(e.getEventType())) {
                try {
                    JsonNode payload = objectMapper.readTree(e.getPayload());
                    JsonNode seed = payload.path("summary_seed");
                    String summary = seed.path("summary").asText("");
                    if (!summary.isBlank()) {
                        ObjectNode normalized = objectMapper.createObjectNode();
                        normalized.put("summary", summary);
                        normalized.put("summaryHash", seed.path("summaryHash").asText(""));
                        normalized.put("contextEpoch", seed.path("contextEpoch").asText(""));
                        normalized.put("up_to_sequence", e.getSequence());
                        return normalized;
                    }
                } catch (Exception ex) {
                    ContextService.logger.warn("[LIFECYCLE] service=cp event=fork_seed_payload_parse_failed sessionId={}",
                            sessionId);
                    return null;
                }
            }
        }
        return null;
    }
    int countRecentWindow(ObjectNode context) {
        tools.jackson.databind.JsonNode messages = context.get("messages");
        if (messages == null || !messages.isArray()) {
            return 0;
        }
        return Math.min(ContextService.KEEP_RECENT_MESSAGES, messages.size());
    }
    long latestVisibleSequence(String sessionId, ContextService.BranchScope scope) {
        List<ContextEvent> events = eventStoreService.read(sessionId, 0L, scope.visibility());
        return events.isEmpty() ? 0L : events.get(events.size() - 1).getSequence();
    }
    tools.jackson.databind.JsonNode latestUsage(
            String sessionId, com.cc01cc.p.xihe.cp.chat.service.BranchPathService.BranchVisibility visibility) {
        List<com.cc01cc.p.xihe.cp.context.entity.ContextEvent> events =
                eventStoreService.read(sessionId, 0L, visibility);
        for (int i = events.size() - 1; i >= 0; i--) {
            com.cc01cc.p.xihe.cp.context.entity.ContextEvent e = events.get(i);
            if ("llm.usage".equals(e.getEventType())) {
                try {
                    return objectMapper.readTree(e.getPayload());
                } catch (Exception ex) {
                    ContextService.logger.warn("[LIFECYCLE] service=cp event=usage_event_parse_failed sessionId={}", sessionId);
                    return null;
                }
            }
        }
        return null;
    }
    boolean shouldAutoCompact(String sessionId, ContextService.BranchScope scope) {
        ObjectNode context = projectionService.projectUpTo(
                sessionId, eventStoreService.getLatestSequence(sessionId), scope.visibility());
        if (context == null) {
            return false;
        }
        if (isCompactionCircuitOpen(sessionId, scope)) {
            if (hasSignificantGrowth(sessionId, scope, context)) {
                closeCompactionCircuit(sessionId, context, scope);
                ContextService.logger.info("[LIFECYCLE] service=cp event=context_compaction_circuit_closed sessionId={} branchId={}",
                        sessionId, scope.branchId());
            } else {
                return false;
            }
        }
        tools.jackson.databind.JsonNode previous = latestCompaction(sessionId, scope.visibility());
        if (previous != null && previous.has("up_to_sequence")) {
            String previousTrigger = previous.path("trigger").asText("auto");
            if (!"overflow".equals(previousTrigger)) {
                long latestSeq = latestVisibleSequence(sessionId, scope);
                if (latestSeq - previous.get("up_to_sequence").asLong() < ContextService.COMPACTION_COOLDOWN_EVENTS) {
                    return false;
                }
            }
        }
        tools.jackson.databind.JsonNode messages = context.get("messages");
        int messageCount = messages != null && messages.isArray() ? messages.size() : 0;
        tools.jackson.databind.JsonNode usage = latestUsage(sessionId, scope.visibility());
        if (usage != null) {
            long inputTokens = usage.path("usage").path("inputTokens").asLong(
                    usage.path("inputTokens").asLong(0));
            long window = usage.path("usage").path("windowTokens").asLong(
                    usage.path("windowTokens").asLong(0));
            if (inputTokens > 0 && window > 0 && inputTokens >= (long) (window * ContextService.SOFT_THRESHOLD_PCT)) {
                return true;
            }
        }
        if (messageCount >= ContextService.MIN_MESSAGES_TO_COMPACTION && messageCount > 50) {
            return true;
        }
        tools.jackson.databind.JsonNode meta = context.get("metadata");
        if (meta != null && meta.has("token_count") && meta.get("token_count").asInt(0) > 100000) {
            return true;
        }
        if (meta != null && meta.has("tool_calls")) {
            tools.jackson.databind.JsonNode toolCalls = meta.get("tool_calls");
            if (toolCalls.isArray() && toolCalls.size() > 20) {
                return true;
            }
        }
        return false;
    }
    tools.jackson.databind.JsonNode latestOpenCircuit(String sessionId, ContextService.BranchScope scope) {
        List<ContextEvent> events = eventStoreService.read(sessionId, 0L, scope.visibility());
        for (int i = events.size() - 1; i >= 0; i--) {
            ContextEvent e = events.get(i);
            if ("context.compaction_circuit".equals(e.getEventType())) {
                try {
                    var payload = objectMapper.readTree(e.getPayload());
                    if ("open".equals(payload.path("state").asText())) {
                        return payload;
                    }
                    return null;
                } catch (Exception ex) {
                    ContextService.logger.warn("[LIFECYCLE] service=cp event=circuit_payload_parse_failed sessionId={}", sessionId);
                    return null;
                }
            }
        }
        return null;
    }
    boolean isCompactionCircuitOpen(String sessionId, ContextService.BranchScope scope) {
        return latestOpenCircuit(sessionId, scope) != null;
    }
    boolean hasSignificantGrowth(String sessionId, ContextService.BranchScope scope, ObjectNode context) {
        var open = latestOpenCircuit(sessionId, scope);
        if (open == null) {
            return false;
        }
        long residualAtOpen = open.path("residualTokens").asLong(0);
        long current = owner.estimateInputTokens(context);
        return residualAtOpen > 0 && current >= (long) (residualAtOpen * 1.15);
    }
    void closeCompactionCircuit(String sessionId, ObjectNode context, ContextService.BranchScope scope) {
        eventStoreService.append(sessionId,
                context.path("workspace_id").asText(""),
                context.path("user_id").asText(""),
                "context.compaction_circuit", Map.of(
                        "state", "closed",
                        "reason", "significant_growth"
                ), scope.runId(), scope.branchId());
        compactionNotice.sendCompactionNotice(sessionId, "closed", "significant_growth");
    }
    String computeSha256(String data) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "hash_error";
        }
    }
}
