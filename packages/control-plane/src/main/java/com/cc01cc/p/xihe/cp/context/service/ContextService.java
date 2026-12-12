package com.cc01cc.p.xihe.cp.context.service;

import com.cc01cc.p.xihe.cp.context.entity.ContextEvent;
import com.cc01cc.p.xihe.cp.context.summary.ConstraintExtractor;
import com.cc01cc.p.xihe.cp.context.summary.SummaryProvider;
import com.cc01cc.p.xihe.cp.context.summary.SummarySections;
import com.cc01cc.p.xihe.cp.usage.UsageCostMapper;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
public class ContextService {
    private static final Logger logger = LoggerFactory.getLogger(ContextService.class);
    private final EventStoreService eventStoreService;
    private final ContextProjectionService projectionService;
    private final ObjectMapper objectMapper;
    private final CompactionNoticePort compactionNotice;
    private final SummaryProvider summaryProvider;
    private final UsageCostMapper usageCostMapper;
    private final ConstraintExtractor constraintExtractor;
    private final com.cc01cc.p.xihe.cp.chat.service.BranchPathService branchPathService;
    private final com.cc01cc.p.xihe.cp.principal.service.AgentMemoryPassiveWriter passiveMemoryWriter;
    public ContextService(EventStoreService eventStoreService,
                          ContextProjectionService projectionService,
                          ObjectMapper objectMapper,
                          CompactionNoticePort compactionNotice,
                          SummaryProvider summaryProvider,
                          UsageCostMapper usageCostMapper,
                          ConstraintExtractor constraintExtractor,
                          com.cc01cc.p.xihe.cp.chat.service.BranchPathService branchPathService,
                          com.cc01cc.p.xihe.cp.principal.service.AgentMemoryPassiveWriter passiveMemoryWriter) {
        this.eventStoreService = eventStoreService;
        this.objectMapper = objectMapper;
        this.projectionService = projectionService;
        this.compactionNotice = compactionNotice;
        this.summaryProvider = summaryProvider;
        this.usageCostMapper = usageCostMapper;
        this.constraintExtractor = constraintExtractor;
        this.branchPathService = branchPathService;
        this.passiveMemoryWriter = passiveMemoryWriter;
    }
    private String resolveScopeBranch(String sessionId, String runId, String branchId) {
        boolean explicit = branchId != null && !branchId.isBlank();
        boolean hasRun = runId != null && !runId.isBlank();
        if (hasRun) {
            String derived = branchPathService.deriveBranchForRun(sessionId, runId);
            if (explicit && !derived.equals(branchId)) {
                throw new com.cc01cc.p.xihe.cp.config.CpApiException(
                        org.springframework.http.HttpStatus.CONFLICT, "BRANCH_RUN_MISMATCH",
                        "runId resolves to a different branch than the requested branchId");
            }
            return derived;
        }
        if (explicit) {
            branchPathService.resolveVisibility(sessionId, branchId);
            return branchId;
        }
        return branchPathService.ensureRootBranchId(sessionId);
    }
    private record BranchScope(String branchId, String runId,
                               com.cc01cc.p.xihe.cp.chat.service.BranchPathService.BranchVisibility visibility) {
    }
    private BranchScope resolveScope(String sessionId, String runId, String branchId) {
        String scopeBranch = resolveScopeBranch(sessionId, runId, branchId);
        return new BranchScope(scopeBranch, runId, branchPathService.resolveVisibility(sessionId, scopeBranch));
    }
    @Transactional
    public ContextEvent appendEvent(String sessionId, String workspaceId, String userId,
                                    String eventType, Object payload) {
        return appendEvent(sessionId, workspaceId, userId, eventType, payload, null);
    }
    @Transactional
    public ContextEvent appendEvent(String sessionId, String workspaceId, String userId,
            String eventType, Object payload, String correlationId) {
        return appendEvent(sessionId, workspaceId, userId, eventType, payload, correlationId, null);
    }
    @Transactional
    public ContextEvent appendEvent(String sessionId, String workspaceId, String userId,
            String eventType, Object payload, String correlationId, String eventId) {
        return eventStoreService.append(sessionId, workspaceId, userId, eventType, payload,
                correlationId, null, eventId);
    }
    @Transactional
    public List<ContextEvent> appendBatch(String sessionId, String workspaceId, String userId,
                                          List<EventStoreService.EventPayload> payloads) {
        return eventStoreService.appendBatch(sessionId, workspaceId, userId, payloads);
    }
    @Transactional
    public ObjectNode getSnapshot(String sessionId, String workspaceId, String userId, Long afterSequence) {
        return getSnapshot(sessionId, workspaceId, userId, afterSequence, null, null);
    }
    @Transactional
    public ObjectNode getSnapshot(String sessionId, String workspaceId, String userId, Long afterSequence,
                                  String branchId, String runId) {
        long effectiveAfter = afterSequence != null ? afterSequence : 0L;
        String scopeBranch = resolveScopeBranch(sessionId, runId, branchId);
        return projectionService.projectAndSave(sessionId, workspaceId, userId, effectiveAfter, scopeBranch);
    }
    @Transactional
    public String getSnapshotJson(String sessionId, String workspaceId, String userId, Long afterSequence,
                                  String branchId, String runId) {
        long effectiveAfter = afterSequence != null ? afterSequence : 0L;
        String scopeBranch = resolveScopeBranch(sessionId, runId, branchId);
        if (effectiveAfter <= 0) {
            Optional<String> current = projectionService.currentSnapshotPayload(sessionId, scopeBranch);
            if (current.isPresent()) {
                return current.get();
            }
        }
        return projectionService.projectAndSave(sessionId, workspaceId, userId, effectiveAfter, scopeBranch)
                .toString();
    }
    @Transactional(readOnly = true)
    public ObjectNode buildForkSeed(String sessionId, String branchId, long anchorCursor) {
        BranchScope scope = resolveScope(sessionId, null, branchId);
        long branchLatest = latestVisibleSequence(sessionId, scope);
        if (anchorCursor < 0 || anchorCursor > branchLatest) {
            throw new com.cc01cc.p.xihe.cp.config.CpApiException(
                    org.springframework.http.HttpStatus.CONFLICT, "BRANCH_ANCHOR_UNAVAILABLE",
                    "The selected anchor cursor is outside the visible branch path");
        }
        ObjectNode source = projectionService.projectUpTo(sessionId, anchorCursor, scope.visibility());
        JsonNode sourceMessages = source.path("messages");
        if (!sourceMessages.isArray()) {
            throw new IllegalStateException("Branch projection messages are not an array");
        }
        ArrayNode messages = objectMapper.createArrayNode();
        for (JsonNode sourceMessage : sourceMessages) {
            String role = sourceMessage.path("role").asText();
            if (!sourceMessage.isObject()
                    || !List.of("human", "ai", "tool").contains(role)
                    || !sourceMessage.path("content").isTextual()) {
                throw new IllegalStateException("Branch projection contains an invalid message");
            }
            ObjectNode message = objectMapper.createObjectNode();
            for (String field : sourceMessage.propertyNames()) {
                message.set(field, sourceMessage.get(field));
            }
            messages.add(message);
        }
        ObjectNode seed = objectMapper.createObjectNode();
        seed.set("messages", messages);
        JsonNode summary = latestCompaction(sessionId, scope.visibility(), anchorCursor);
        if (summary != null && summary.path("summary").isTextual()
                && !summary.path("summary").asText().isBlank()) {
            String summaryText = summary.path("summary").asText();
            String summaryHash = summary.path("summaryHash").asText("");
            seed.put("summary", summaryText);
            seed.put("summaryHash", summaryHash.isBlank() ? computeSha256(summaryText) : summaryHash);
        }
        return seed;
    }
    @Transactional(readOnly = true)
    public List<ContextEvent> readEvents(String sessionId, Long afterSequence) {
        return eventStoreService.read(sessionId, afterSequence);
    }
    @Transactional
    public Map<String, Object> replay(String sessionId, String workspaceId, String userId, Long afterSequence) {
        long effectiveAfter = afterSequence != null ? afterSequence : 0L;
        ObjectNode snapshot = projectionService.projectAndSave(sessionId, workspaceId, userId, effectiveAfter);
        List<ContextEvent> events = eventStoreService.read(sessionId, effectiveAfter);
        return Map.of("snapshot", snapshot, "events", events);
    }
    @Transactional(readOnly = true)
    public Long getLatestSequence(String sessionId) {
        return eventStoreService.getLatestSequence(sessionId);
    }
    @Transactional
    public void deleteSessionData(String sessionId) {
        projectionService.deleteSessionProjection(sessionId);
        eventStoreService.deleteSessionEvents(sessionId);
    }
    @Transactional
    public Long fork(String sourceSessionId, Long atSequence, String newSessionId,
                     String workspaceId, String userId) {
        Long latestSequence = eventStoreService.fork(
                sourceSessionId, atSequence, newSessionId, workspaceId, userId);
        eventStoreService.append(newSessionId, workspaceId, userId, "session.forked", Map.of(
                "source_session_id", sourceSessionId,
                "at_sequence", atSequence
        ));
        return eventStoreService.getLatestSequence(newSessionId);
    }
    static final int KEEP_RECENT_MESSAGES = 10;
    public ContextEvent compact(String sessionId, String workspaceId, String userId, Long upToSequence) {
        return compact(sessionId, workspaceId, userId, upToSequence, "auto", null);
    }
    public ContextEvent compact(String sessionId, String workspaceId, String userId, Long upToSequence,
                                String trigger) {
        return compact(sessionId, workspaceId, userId, upToSequence, trigger, null);
    }
    public ContextEvent compactForOverflow(String sessionId, String workspaceId, String userId) {
        return compactForOverflow(sessionId, workspaceId, userId, null);
    }
    public ContextEvent compactForOverflow(String sessionId, String workspaceId, String userId, String runId) {
        return compactForOverflow(sessionId, workspaceId, userId, runId, null);
    }
    public ContextEvent compactForOverflow(String sessionId, String workspaceId, String userId, String runId,
                                           SummaryProvider.RunSummaryConfig runConfig) {
        logger.info("[LIFECYCLE] service=cp event=context_overflow_compaction sessionId={}", sessionId);
        return compact(sessionId, workspaceId, userId, null, "overflow", runId, null, runConfig);
    }
    public ContextEvent compact(String sessionId, String workspaceId, String userId, Long upToSequence,
                                String trigger, String runId) {
        return compact(sessionId, workspaceId, userId, upToSequence, trigger, runId, null, null);
    }
    public ContextEvent compact(String sessionId, String workspaceId, String userId, Long upToSequence,
                                String trigger, String runId, String branchId) {
        return compact(sessionId, workspaceId, userId, upToSequence, trigger, runId, branchId, null);
    }
    public ContextEvent compact(String sessionId, String workspaceId, String userId, Long upToSequence,
                                String trigger, String runId, String branchId,
                                SummaryProvider.RunSummaryConfig runConfig) {
        BranchScope scope = resolveScope(sessionId, runId, branchId);
        long branchLatest = latestVisibleSequence(sessionId, scope);
        long effectiveUpTo = upToSequence != null ? Math.min(upToSequence, branchLatest) : branchLatest;
        String effectiveTrigger = trigger == null || trigger.isBlank() ? "auto" : trigger;
        tools.jackson.databind.JsonNode previous = latestCompaction(sessionId, scope.visibility());
        long previousCursor = previous != null && previous.has("up_to_sequence")
                ? previous.get("up_to_sequence").asLong() : 0L;
        String previousSummary = previous != null && previous.has("summary")
                ? previous.get("summary").asText() : null;
        ObjectNode context = projectionService.projectUpTo(sessionId, effectiveUpTo, scope.visibility());
        long beforeTokens = estimateInputTokens(context);
        SummaryProvider.SummaryResult result = summaryProvider.summarize(new SummaryProvider.SummaryRequest(
                sessionId, workspaceId, userId, context, previousSummary, previousCursor, effectiveTrigger, runId,
                runConfig));
        String summary = result.summary();
        String provider = result.provider();
        String model = result.model() == null ? "" : result.model();
        long durationMs = result.durationMs();
        String source = result.source();
        String fallbackReason = result.fallbackReason();
        Map<String, Object> usage = result.usage();
        if (!passesShrinkValidation(context, previousSummary, summary)) {
            logger.warn("[LIFECYCLE] service=cp event=compaction_shrink_failed sessionId={} trigger={} summaryChars={} priorChars={}",
                    sessionId, effectiveTrigger, summary.length(),
                    previousSummary == null ? 0 : previousSummary.length());
            recordIneffectiveCompaction(sessionId, workspaceId, userId, scope);
            summary = buildTruncationOnlySummary(sessionId, context, previousSummary);
            provider = "rule";
            model = "";
            fallbackReason = "shrink_failed";
        }
        long afterTokens = estimateAfterCompaction(context, summary);
        String summaryHash = computeSha256(summary);
        String newEpochId = java.util.UUID.randomUUID().toString();
        java.util.List<String> keptItemIds = new java.util.ArrayList<>();
        tools.jackson.databind.JsonNode taskPlan = context.get("metadata").get("task_plan");
        if (taskPlan != null && taskPlan.has("items")) {
            for (tools.jackson.databind.JsonNode item : taskPlan.get("items")) {
                String status = item.has("status") ? item.get("status").asText() : "pending";
                if (!"completed".equals(status) && item.has("id")) {
                    keptItemIds.add(item.get("id").asText());
                }
            }
        }
        int keptRecent = countRecentWindow(context);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("up_to_sequence", effectiveUpTo);
        payload.put("summary", summary);
        payload.put("summaryHash", summaryHash);
        payload.put("contextEpoch", newEpochId);
        payload.put("keptItemIds", keptItemIds);
        payload.put("compacted_message_count", context.get("messages").size());
        payload.put("kept_recent_count", keptRecent);
        payload.put("trigger", effectiveTrigger);
        payload.put("provider", provider);
        payload.put("model", model);
        payload.put("durationMs", durationMs);
        payload.put("beforeTokens", beforeTokens);
        payload.put("afterTokens", afterTokens);
        payload.put("source", source == null ? "estimated" : source);
        if (fallbackReason != null) {
            payload.put("fallbackReason", fallbackReason);
        }
        if (usage != null) {
            String usageModel = usage.get("model") instanceof String s && !s.isBlank() ? s : model;
            payload.put("usage", usageCostMapper.withCost(usageModel, usage, sessionId));
        }
        String appliedType = "manual".equals(effectiveTrigger)
                ? "compaction.manual_applied"
                : "compaction.applied";
        ContextEvent applied = eventStoreService.append(
                sessionId, workspaceId, userId, appliedType, payload,
                scope.runId(), scope.branchId());
        applyRecoveryBand(sessionId, workspaceId, userId, context, effectiveTrigger, scope);
        writePassiveMemory(sessionId, workspaceId, effectiveTrigger, effectiveUpTo, summary);
        return applied;
    }
    private void writePassiveMemory(String sessionId, String workspaceId, String trigger, long cursor,
                                    String summary) {
        try {
            passiveMemoryWriter.onCompaction(new com.cc01cc.p.xihe.cp.principal.service.AgentMemoryPassiveWriter
                    .CompactionEnd(sessionId, workspaceId, trigger, cursor, summary));
        } catch (Exception passiveFailure) {
            logger.warn("[LIFECYCLE] service=cp event={} outcome=failed reason={} sessionId={} trigger={} "
                            + "error={}", com.cc01cc.p.xihe.cp.principal.service.AgentMemoryPassiveWriter.EVENT,
                    com.cc01cc.p.xihe.cp.principal.service.AgentMemoryPassiveWriter.REASON_UNEXPECTED, sessionId,
                    trigger, passiveFailure.getClass().getSimpleName());
        }
    }
    private long estimateAfterCompaction(ObjectNode context, String summary) {
        int chars = summary == null ? 0 : summary.length();
        ArrayNode messages = (ArrayNode) context.get("messages");
        if (messages != null) {
            int size = messages.size();
            int recentStart = Math.max(0, size - KEEP_RECENT_MESSAGES);
            for (int i = recentStart; i < size; i++) {
                chars += historyChars(messages.get(i));
            }
        }
        tools.jackson.databind.JsonNode epoch = context.get("epoch");
        if (epoch != null) {
            chars += epoch.path("l1_rendered").asText("").length();
        }
        return Math.max(1, chars / 4);
    }
    private boolean passesShrinkValidation(ObjectNode context, String previousSummary, String summary) {
        if (previousSummary == null || previousSummary.isBlank()) {
            return true;
        }
        ArrayNode messages = (ArrayNode) context.get("messages");
        if (messages == null) {
            return true;
        }
        int sourceChars = previousSummary.length();
        int size = messages.size();
        int recentStart = Math.max(0, size - KEEP_RECENT_MESSAGES);
        for (int i = 0; i < recentStart; i++) {
            sourceChars += historyChars(messages.get(i));
        }
        return summary.length() < sourceChars || summary.length() <= previousSummary.length();
    }
    private String buildTruncationOnlySummary(String sessionId, ObjectNode context, String previousSummary) {
        ArrayNode messages = (ArrayNode) context.get("messages");
        StringBuilder sb = new StringBuilder();
        sb.append(SummarySections.GOAL).append(" (compacted by truncation)\n");
        Map<String, String> prior = SummarySections.parse(previousSummary);
        String constraints = constraintExtractor.renderSection(
                sessionId, messages, prior.get(SummarySections.CONSTRAINTS));
        if (constraints != null) {
            sb.append(constraints).append('\n');
        }
        sb.append(SummarySections.RECENT).append(' ');
        if (messages != null) {
            int size = messages.size();
            int recentStart = Math.max(0, size - KEEP_RECENT_MESSAGES);
            List<String> recent = new ArrayList<>();
            for (int i = recentStart; i < size; i++) {
                String role = messages.get(i).path("role").asText("");
                String content = messages.get(i).path("content").asText("");
                if (content.isBlank()) {
                    continue;
                }
                recent.add("[" + role + "] " + (content.length() > 200 ? content.substring(0, 200) : content));
            }
            for (int i = 0; i < recent.size(); i++) {
                sb.append(recent.get(i)).append(i < recent.size() - 1 ? " ; " : "");
            }
        }
        return sb.toString();
    }
    private void recordIneffectiveCompaction(String sessionId, String workspaceId, String userId,
                                             BranchScope scope) {
        eventStoreService.append(sessionId, workspaceId, userId, "context.compaction_ineffective", Map.of(
                "reason", "shrink_validation_failed"
        ), scope.runId(), scope.branchId());
    }
    private void applyRecoveryBand(String sessionId, String workspaceId, String userId,
                                   ObjectNode context, String trigger, BranchScope scope) {
        long residual = estimateInputTokens(context);
        long window = resolveWindowTokens(sessionId, scope, null);
        long bandLimit = (long) (window * SOFT_THRESHOLD_PCT * RECOVERY_BAND);
        if (residual < bandLimit) {
            return;
        }
        logger.warn("[LIFECYCLE] service=cp event=context_compaction_circuit_open sessionId={} residual={} bandLimit={} trigger={}",
                sessionId, residual, bandLimit, trigger);
        eventStoreService.append(sessionId, workspaceId, userId, "context.compaction_circuit", Map.of(
                "state", "open",
                "reason", "recovery_band",
                "residualTokens", residual,
                "bandLimit", bandLimit,
                "trigger", trigger == null ? "auto" : trigger
        ), scope.runId(), scope.branchId());
        compactionNotice.sendCompactionNotice(sessionId, "open", "recovery_band");
    }
    public boolean preflightRetryAfterOverflow(String sessionId, Long configuredMaxInputTokens) {
        return preflightRetryAfterOverflow(sessionId, configuredMaxInputTokens, null);
    }
    public boolean preflightRetryAfterOverflow(String sessionId, Long configuredMaxInputTokens, String runId) {
        BranchScope scope = resolveScope(sessionId, runId, null);
        ObjectNode context = projectionService.projectUpTo(
                sessionId, eventStoreService.getLatestSequence(sessionId), scope.visibility());
        if (context == null) {
            return false;
        }
        long estimate = estimateInputTokens(context);
        long threshold = resolveWindowTokens(sessionId, scope, configuredMaxInputTokens);
        long limit = (long) (threshold * SOFT_THRESHOLD_PCT * 1.10);
        boolean canRetry = estimate < limit;
        logger.info("[LIFECYCLE] service=cp event=context_overflow_preflight sessionId={} branchId={} estimate={} threshold={} limit={} canRetry={}",
                sessionId, scope.branchId(), estimate, threshold, limit, canRetry);
        return canRetry;
    }
    private static int historyChars(JsonNode message) {
        return message.has("nativeRecords") ? message.path("nativeRecords").toString().length()
                : message.path("content").asText("").length();
    }
    private long estimateInputTokens(ObjectNode context) {
        int chars = 0;
        tools.jackson.databind.JsonNode messages = context.get("messages");
        if (messages != null && messages.isArray()) {
            for (tools.jackson.databind.JsonNode msg : messages) {
                chars += historyChars(msg);
            }
        }
        tools.jackson.databind.JsonNode epoch = context.get("epoch");
        if (epoch != null) {
            tools.jackson.databind.JsonNode sysMsgs = epoch.get("system_messages");
            if (sysMsgs != null && sysMsgs.isArray()) {
                for (tools.jackson.databind.JsonNode s : sysMsgs) {
                    chars += s.asText("").length();
                }
            }
            chars += epoch.path("l1_rendered").asText("").length();
        }
        return Math.max(1, chars / 4);
    }
    private long resolveWindowTokens(String sessionId, BranchScope scope, Long configuredMaxInputTokens) {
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
    public tools.jackson.databind.JsonNode latestCompaction(String sessionId, String branchId) {
        return latestCompaction(sessionId, branchId, null);
    }
    public tools.jackson.databind.JsonNode latestCompaction(
            String sessionId, String branchId, Long upToSequence) {
        BranchScope scope = resolveScope(sessionId, null, branchId);
        long upperBound = upToSequence == null
                ? Long.MAX_VALUE
                : Math.min(upToSequence, latestVisibleSequence(sessionId, scope));
        return latestCompaction(sessionId, scope.visibility(), upperBound);
    }
    private tools.jackson.databind.JsonNode latestCompaction(
            String sessionId, com.cc01cc.p.xihe.cp.chat.service.BranchPathService.BranchVisibility visibility) {
        return latestCompaction(sessionId, visibility, Long.MAX_VALUE);
    }
    private tools.jackson.databind.JsonNode latestCompaction(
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
                    logger.warn("[LIFECYCLE] service=cp event=compaction_payload_parse_failed sessionId={}", sessionId);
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
                    logger.warn("[LIFECYCLE] service=cp event=fork_seed_payload_parse_failed sessionId={}",
                            sessionId);
                    return null;
                }
            }
        }
        return null;
    }
    private int countRecentWindow(ObjectNode context) {
        tools.jackson.databind.JsonNode messages = context.get("messages");
        if (messages == null || !messages.isArray()) {
            return 0;
        }
        return Math.min(KEEP_RECENT_MESSAGES, messages.size());
    }
    private long latestVisibleSequence(String sessionId, BranchScope scope) {
        List<ContextEvent> events = eventStoreService.read(sessionId, 0L, scope.visibility());
        return events.isEmpty() ? 0L : events.get(events.size() - 1).getSequence();
    }
    @Transactional(readOnly = true)
    public long latestVisibleSequence(String sessionId, String branchId) {
        BranchScope scope = resolveScope(sessionId, null, branchId);
        return latestVisibleSequence(sessionId, scope);
    }
    static final double SOFT_THRESHOLD_PCT = 0.70;
    static final int MIN_MESSAGES_TO_COMPACTION = 12;
    static final int COMPACTION_COOLDOWN_EVENTS = 10;
    static final int MAX_CONSECUTIVE_INEFFECTIVE = 3;
    static final double RECOVERY_BAND = 0.8;
    static final double CIRCUIT_RECOVERY_GROWTH = 1.0;
    public tools.jackson.databind.JsonNode latestUsage(String sessionId) {
        return latestUsage(sessionId, branchPathService.rootVisibility(sessionId));
    }
    public tools.jackson.databind.JsonNode latestUsage(String sessionId, String branchId) {
        BranchScope scope = resolveScope(sessionId, null, branchId);
        return latestUsage(sessionId, scope.visibility());
    }
    private tools.jackson.databind.JsonNode latestUsage(
            String sessionId, com.cc01cc.p.xihe.cp.chat.service.BranchPathService.BranchVisibility visibility) {
        List<com.cc01cc.p.xihe.cp.context.entity.ContextEvent> events =
                eventStoreService.read(sessionId, 0L, visibility);
        for (int i = events.size() - 1; i >= 0; i--) {
            com.cc01cc.p.xihe.cp.context.entity.ContextEvent e = events.get(i);
            if ("llm.usage".equals(e.getEventType())) {
                try {
                    return objectMapper.readTree(e.getPayload());
                } catch (Exception ex) {
                    logger.warn("[LIFECYCLE] service=cp event=usage_event_parse_failed sessionId={}", sessionId);
                    return null;
                }
            }
        }
        return null;
    }
    public boolean shouldAutoCompact(String sessionId) {
        return shouldAutoCompact(sessionId, (String) null);
    }
    public boolean shouldAutoCompact(String sessionId, String runId) {
        BranchScope scope = resolveScope(sessionId, runId, null);
        return shouldAutoCompact(sessionId, scope);
    }
    private boolean shouldAutoCompact(String sessionId, BranchScope scope) {
        ObjectNode context = projectionService.projectUpTo(
                sessionId, eventStoreService.getLatestSequence(sessionId), scope.visibility());
        if (context == null) {
            return false;
        }
        if (isCompactionCircuitOpen(sessionId, scope)) {
            if (hasSignificantGrowth(sessionId, scope, context)) {
                closeCompactionCircuit(sessionId, context, scope);
                logger.info("[LIFECYCLE] service=cp event=context_compaction_circuit_closed sessionId={} branchId={}",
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
                if (latestSeq - previous.get("up_to_sequence").asLong() < COMPACTION_COOLDOWN_EVENTS) {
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
            if (inputTokens > 0 && window > 0 && inputTokens >= (long) (window * SOFT_THRESHOLD_PCT)) {
                return true;
            }
        }
        if (messageCount >= MIN_MESSAGES_TO_COMPACTION && messageCount > 50) {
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
    public tools.jackson.databind.JsonNode latestOpenCircuit(String sessionId, String branchId) {
        BranchScope scope = resolveScope(sessionId, null, branchId);
        return latestOpenCircuit(sessionId, scope);
    }
    private tools.jackson.databind.JsonNode latestOpenCircuit(String sessionId, BranchScope scope) {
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
                    logger.warn("[LIFECYCLE] service=cp event=circuit_payload_parse_failed sessionId={}", sessionId);
                    return null;
                }
            }
        }
        return null;
    }
    private boolean isCompactionCircuitOpen(String sessionId, BranchScope scope) {
        return latestOpenCircuit(sessionId, scope) != null;
    }
    private boolean hasSignificantGrowth(String sessionId, BranchScope scope, ObjectNode context) {
        var open = latestOpenCircuit(sessionId, scope);
        if (open == null) {
            return false;
        }
        long residualAtOpen = open.path("residualTokens").asLong(0);
        long current = estimateInputTokens(context);
        return residualAtOpen > 0 && current >= (long) (residualAtOpen * 1.15);
    }
    private void closeCompactionCircuit(String sessionId, ObjectNode context, BranchScope scope) {
        eventStoreService.append(sessionId,
                context.path("workspace_id").asText(""),
                context.path("user_id").asText(""),
                "context.compaction_circuit", Map.of(
                        "state", "closed",
                        "reason", "significant_growth"
                ), scope.runId(), scope.branchId());
        compactionNotice.sendCompactionNotice(sessionId, "closed", "significant_growth");
    }
    private String computeSha256(String data) {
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
