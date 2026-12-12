package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRunHistory;
import com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.mcp.McpInvocationService;
import com.cc01cc.p.xihe.cp.operation.JobScopeClosureService;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.InboxRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.checkpoint.service.RunCheckpointService;
import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.event.EventKeys;
import jakarta.persistence.EntityManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class ChatRunTerminalService {
    private static final Logger logger = LoggerFactory.getLogger(ChatRunTerminalService.class);
    private static final String TERMINAL_APPLICATION_NAME_PREFIX = "xihe-terminal-";
    private static final ObjectMapper SHARED_OBJECT_MAPPER = new ObjectMapper();
    public enum TerminalSource {
        STREAM(ChatRunHistory.EVENT_TERMINAL, ChatRunHistory.SOURCE_STREAM),
        CANCELLATION(ChatRunHistory.EVENT_CANCEL, ChatRunHistory.SOURCE_CANCELLATION),
        RECONCILIATION(ChatRunHistory.EVENT_RECOVERY, ChatRunHistory.SOURCE_RECONCILIATION);
        private final String eventType;
        private final String source;
        TerminalSource(String eventType, String source) {
            this.eventType = eventType;
            this.source = source;
        }
        public String eventType() {
            return eventType;
        }
        public String source() {
            return source;
        }
    }
    public enum Outcome {
        COMMITTED,
        NOT_FOUND,
        LOST
    }
    public record TerminalRequest(
            String runId,
            Collection<String> expectedStatuses,
            String status,
            String terminalOutcome,
            String errorCode,
            String errorDetail,
            int tokenCount,
            int assistantChars,
            TerminalSource source,
            Object usagePayload,
            String budgetDimension,
            JsonNode contextTruncation) {
        public TerminalRequest {
            expectedStatuses = expectedStatuses == null ? List.of() : List.copyOf(expectedStatuses);
        }
        public TerminalRequest(String runId, Collection<String> expectedStatuses, String status,
                               String terminalOutcome, String errorCode, String errorDetail,
                               int tokenCount, int assistantChars, TerminalSource source,
                               Object usagePayload) {
            this(runId, expectedStatuses, status, terminalOutcome, errorCode, errorDetail,
                    tokenCount, assistantChars, source, usagePayload, null, null);
        }
        public TerminalRequest(String runId, Collection<String> expectedStatuses, String status,
                               String terminalOutcome, String errorCode, String errorDetail,
                               int tokenCount, int assistantChars, TerminalSource source,
                               Object usagePayload, String budgetDimension) {
            this(runId, expectedStatuses, status, terminalOutcome, errorCode, errorDetail,
                    tokenCount, assistantChars, source, usagePayload, budgetDimension, null);
        }
    }
    public record TerminalResult(Outcome outcome, String currentStatus) {
        public boolean committed() {
            return outcome == Outcome.COMMITTED;
        }
    }
    private record ParentLink(
            UUID sessionId,
            UUID runId,
            UUID waitingToolCallId,
            boolean missing,
            boolean alreadyTerminal,
            String currentStatus) {}
    private final DbLockTimeout dbLockTimeout;
    private final String datasourceUrl;
    private final EntityManager entityManager;
    private final ChatRunRepository chatRuns;
    private final SessionRepository sessions;
    private final ApprovalService approvalService;
    private final UserQuestionService userQuestionService;
    private final ChatRunHistoryWriter historyWriter;
    private final EventStoreService eventStoreService;
    private final McpInvocationService mcpInvocationService;
    private final JobScopeClosureService jobScopeClosureService;
    private final RunCheckpointService checkpoints;
    private final InboxRepository inboxes;
    private final SseEmitterManager sseEmitters;
    private final FollowUpQueueService followUpQueueService;
    private final ChatRunGuidanceService chatRunGuidanceService;
    private final ChatRunTransportService transportAttempts;
    private final com.cc01cc.p.xihe.cp.policy.ResourceGovernor governor;
    private final TriggerEventPublisher triggerEvents;
    private final org.springframework.context.ApplicationEventPublisher eventPublisher; private final com.cc01cc.p.xihe.cp.auth.AgentRunTokenService agentRunTokens;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SpawnChildJoinProjection childJoins;
    public ChatRunTerminalService(
            DbLockTimeout dbLockTimeout,
            @Value("${spring.datasource.url:}") String datasourceUrl,
            EntityManager entityManager,
            ChatRunRepository chatRuns,
            SessionRepository sessions,
            ApprovalService approvalService,
            UserQuestionService userQuestionService,
            ChatRunHistoryWriter historyWriter,
            EventStoreService eventStoreService,
            McpInvocationService mcpInvocationService,
            JobScopeClosureService jobScopeClosureService,
            RunCheckpointService checkpoints,
            InboxRepository inboxes,
            SseEmitterManager sseEmitters,
            FollowUpQueueService followUpQueueService,
    ChatRunGuidanceService chatRunGuidanceService,
            ChatRunTransportService transportAttempts,
            com.cc01cc.p.xihe.cp.policy.ResourceGovernor governor,
            TriggerEventPublisher triggerEvents,
            @org.springframework.beans.factory.annotation.Autowired(required = false)
            org.springframework.context.ApplicationEventPublisher eventPublisher, com.cc01cc.p.xihe.cp.auth.AgentRunTokenService agentRunTokens) {
        this.dbLockTimeout = dbLockTimeout;
        this.datasourceUrl = datasourceUrl;
        this.entityManager = entityManager;
        this.chatRuns = chatRuns;
        this.sessions = sessions;
        this.approvalService = approvalService;
        this.userQuestionService = userQuestionService;
        this.historyWriter = historyWriter;
        this.eventStoreService = eventStoreService;
        this.mcpInvocationService = mcpInvocationService;
        this.jobScopeClosureService = jobScopeClosureService;
        this.checkpoints = checkpoints;
        this.inboxes = inboxes;
        this.sseEmitters = sseEmitters;
        this.followUpQueueService = followUpQueueService;
        this.chatRunGuidanceService = chatRunGuidanceService;
        this.transportAttempts = transportAttempts;
        this.governor = governor;
        this.triggerEvents = triggerEvents;
        this.eventPublisher = eventPublisher; this.agentRunTokens = agentRunTokens;
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public TerminalResult terminalize(TerminalRequest request) {
        dbLockTimeout.apply();
        UUID runId = UUID.fromString(request.runId());
        if (datasourceUrl.startsWith("jdbc:postgresql:")) {
            entityManager.createNativeQuery("select set_config('application_name', :applicationName, true)")
                    .setParameter("applicationName", TERMINAL_APPLICATION_NAME_PREFIX + runId)
                    .getSingleResult();
        }
        ChatRun locator = chatRuns.findById(runId).orElse(null);
        if (locator == null) {
            return new TerminalResult(Outcome.NOT_FOUND, null);
        }
        UUID sessionId = UUID.fromString(locator.getSessionId());
        Session sessionLocator = sessions.findById(sessionId).orElse(null);
        if (sessionLocator == null) {
            logger.warn("[LIFECYCLE] service=cp event=terminal_session_missing runId={} sessionId={}",
                    runId, sessionId);
            return new TerminalResult(Outcome.NOT_FOUND, null);
        }
        ParentLink parentLink = lockParentLink(sessionLocator, runId);
        if (parentLink != null && parentLink.alreadyTerminal()) {
            return new TerminalResult(Outcome.LOST, parentLink.currentStatus());
        }
        Session session = sessions.findByIdForUpdate(sessionId).orElse(null);
        if (session == null) {
            return new TerminalResult(Outcome.NOT_FOUND, null);
        }
        entityManager.refresh(session);
        ChatRun run = chatRuns.findByIdForUpdate(runId).orElse(null);
        if (run == null) {
            return new TerminalResult(Outcome.NOT_FOUND, null);
        }
        entityManager.refresh(run);
        if (!sessionId.equals(UUID.fromString(run.getSessionId()))
                || !sessionId.toString().equals(session.getId().toString())
                || !session.getUserId().equals(run.getUserId())
                || !java.util.Objects.equals(session.getWorkspaceId(), run.getWorkspaceId())) {
            throw terminalInvariant("Run and Session ownership changed while acquiring terminal locks", runId);
        }
        if (isTerminalStatus(run.getStatus())) {
            return new TerminalResult(Outcome.LOST, run.getStatus());
        }
        if (!request.expectedStatuses().contains(run.getStatus())) {
            return new TerminalResult(Outcome.LOST, run.getStatus());
        }
        String fromStatus = run.getStatus();
        Instant terminalAt = Instant.now();
        int changed = chatRuns.terminalTransition(runId, request.expectedStatuses(), request.status(),
                request.terminalOutcome(), request.errorCode(), request.errorDetail(),
                request.tokenCount(), request.assistantChars(), terminalAt);
        if (changed != 1) {
            return new TerminalResult(Outcome.LOST, run.getStatus());
        }
        entityManager.refresh(run); agentRunTokens.revokeForRun(runId);
        if (childJoins != null) {
            childJoins.settleTerminal(runId.toString(), run.getAssistantMessageId(),
                    request.status(), request.errorCode());
        }
        publishChatRunTerminal(run, session, terminalAt);
        run.setContextTruncation(request.contextTruncation());
        releaseGovernorSlotsOnCommit(request.runId());
        approvalService.expirePendingForTerminalRun(runId.toString(), request.status());
        userQuestionService.cancelPendingForTerminalRun(runId, request.status());
        run.setBudgetConsumed(budgetConsumedFrom(request.usagePayload()));
        historyWriter.append(request.source().eventType(), request.source().source(), "system",
                runId, sessionId, fromStatus, request.status(), request.terminalOutcome(),
                request.errorCode(), budgetHistoryPayload(request.budgetDimension()));
        writeUsageEvent(run, request.usagePayload());
        if (parentLink != null && !parentLink.missing()) {
            settleWaitingLink(run);
            upsertChildTerminalInbox(parentLink.sessionId(), sessionId, runId, inboxState(request));
            publishDerivedStateAfterCommit(parentLink.sessionId(), sessionId, runId,
                    inboxState(request), run.getTerminalAt());
        } else if (parentLink != null) {
            logger.warn("[LIFECYCLE] service=cp event=derived_parent_missing runId={} parentSessionId={} parentRunId={}",
                    runId, parentLink.sessionId(), parentLink.runId());
        }
        followUpQueueService.settleTerminal(sessionId.toString(), runId.toString(), request.status());
        chatRunGuidanceService.settleTerminal(runId);
        requestCheckpointAfterCommit(runId.toString());
        requestRunScopeClosureAfterCommit(runId.toString());
        settleStrandedInvocationsAfterCommit(runId.toString(), request);
        reconcileTransportAttemptsAfterCommit(runId.toString(), terminalAt);
        publishRunTerminalizedAfterCommit(sessionId, runId, request.status(), request.terminalOutcome());
        return new TerminalResult(Outcome.COMMITTED, request.status());
    }
    private void publishRunTerminalizedAfterCommit(UUID sessionId, UUID runId, String status,
                                                   String terminalOutcome) {
        if (eventPublisher == null) {
            return;
        }
        Runnable publish = () -> {
            try {
                eventPublisher.publishEvent(new ChatRunTerminalizedEvent(sessionId.toString(),
                        runId.toString(), status, terminalOutcome));
            } catch (RuntimeException publishFailed) {
                logger.warn("[LIFECYCLE] service=cp event=run_terminalized_publish_failed runId={} "
                        + "failureType={}", runId, publishFailed.getClass().getSimpleName());
            }
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager
                    .registerSynchronization(
                            new org.springframework.transaction.support.TransactionSynchronization() {
                                @Override
                                public void afterCommit() {
                                    publish.run();
                                }
                            });
        } else {
            publish.run();
        }
    }
    private void publishChatRunTerminal(ChatRun run, Session session, Instant terminalAt) {
        String workspaceId = run.getWorkspaceId();
        if (workspaceId == null || workspaceId.isBlank()) {
            logger.debug("[LIFECYCLE] service=cp event=chat_run_terminal_event_skipped runId={} "
                    + "reason=workspace_missing", run.getId());
            return;
        }
        Instant occurredAt = run.getTerminalAt() == null ? terminalAt : run.getTerminalAt();
        ObjectNode payload = SHARED_OBJECT_MAPPER.createObjectNode();
        payload.put("runId", run.getId().toString());
        payload.put("sessionId", run.getSessionId());
        payload.put("status", run.getStatus());
        payload.put("terminalOutcome", run.getTerminalOutcome());
        payload.put("terminalAt", occurredAt.toString());
        String parentRunId = parentRunId(run, session);
        if (parentRunId != null) {
            payload.put("parentRunId", parentRunId);
        }
        TriggerRecords.Origin origin = TriggerRecords.Origin.fromJson(run.getTriggerContext());
        triggerEvents.publish(new TriggerRecords.EventDraft(
                "chat.run.terminal:" + run.getId(),
                TriggerTypes.EventType.CHAT_RUN_TERMINAL,
                UUID.fromString(workspaceId),
                TriggerTypes.SourceKind.CHAT_RUN,
                run.getId().toString(),
                TriggerTypes.ActorKind.SYSTEM,
                "system",
                "chat_run",
                run.getId().toString(),
                null,
                TriggerTypes.Visibility.SESSION,
                occurredAt,
                payload,
                null,
                origin.causationEventId(),
                origin.rootEventId(),
                origin.automationDepth()));
    }
    private static String parentRunId(ChatRun run, Session session) {
        String direct = run.getParentRunId();
        if (direct != null && !direct.isBlank()) {
            return direct;
        }
        String waiting = run.getWaitingOnRunId();
        if (waiting != null && !waiting.isBlank()) {
            return waiting;
        }
        if (Session.KIND_SPAWN.equals(session.getKind())
                && session.getSpawnedFromRunId() != null) {
            return session.getSpawnedFromRunId().toString();
        }
        return null;
    }
    private ParentLink lockParentLink(Session childSessionLocator, UUID childRunId) {
        if (!Session.KIND_SPAWN.equals(childSessionLocator.getKind())) {
            return null;
        }
        ChatRun childLocator = chatRuns.findById(childRunId).orElse(null);
        if (childLocator != null && !ChatRun.ORIGIN_SPAWN.equals(childLocator.getOrigin())) {
            return null;
        }
        UUID creationParentSessionId = childSessionLocator.getSpawnedFromSessionId();
        UUID creationParentRunId = childSessionLocator.getSpawnedFromRunId();
        if (creationParentSessionId == null || creationParentRunId == null) {
            throw terminalInvariant("Spawn child is missing parent provenance", childRunId);
        }
        if (childLocator == null) {
            return new ParentLink(creationParentSessionId, creationParentRunId, null, true, false, null);
        }
        String childStatus = chatRuns.findStatusById(childRunId).orElse(null);
        if (isTerminalStatus(childStatus)) {
            return new ParentLink(creationParentSessionId, creationParentRunId, null, false, true, childStatus);
        }
        UUID waitingOnRunId = parseWaiting(childLocator.getWaitingOnRunId());
        UUID waitingToolCallId = parseWaiting(childLocator.getWaitingToolCallId());
        if (waitingOnRunId == null || waitingToolCallId == null) {
            throw terminalInvariant("Spawn child is missing its waiting link", childRunId);
        }
        UUID parentRunId = waitingOnRunId;
        ChatRun parentLocator = chatRuns.findById(parentRunId).orElse(null);
        UUID parentSessionId = parentLocator == null
                ? creationParentSessionId
                : UUID.fromString(parentLocator.getSessionId());
        Session parentSession = sessions.findByIdForUpdate(parentSessionId).orElse(null);
        if (parentSession == null) {
            return new ParentLink(parentSessionId, parentRunId, waitingToolCallId, true, false, null);
        }
        entityManager.refresh(parentSession);
        sessions.findByIdForUpdate(childSessionLocator.getId());
        ChatRun parentRun = chatRuns.findByIdForUpdate(parentRunId).orElse(null);
        if (parentRun == null) {
            return new ParentLink(parentSessionId, parentRunId, waitingToolCallId, true, false, null);
        }
        entityManager.refresh(parentRun);
        if (!parentSessionId.toString().equals(parentRun.getSessionId())
                || !parentSession.getUserId().equals(parentRun.getUserId())
                || !parentSession.getWorkspaceId().equals(parentRun.getWorkspaceId())
                || !parentSession.getUserId().equals(childSessionLocator.getUserId())
                || !parentSession.getWorkspaceId().equals(childSessionLocator.getWorkspaceId())) {
            throw terminalInvariant("Live spawn parent ownership/provenance does not match", childRunId);
        }
        return new ParentLink(parentSessionId, parentRunId, waitingToolCallId, false, false, null);
    }
    private void settleWaitingLink(ChatRun run) {
        if (run.getWaitingOnRunId() == null && run.getWaitingToolCallId() == null) {
            return;
        }
        run.setWaitingOnRunId(null);
        run.setWaitingToolCallId(null);
        chatRuns.save(run);
        logger.debug("[LIFECYCLE] service=cp event=run_waiting_link_settled runId={}", run.getId());
    }
    private static String budgetHistoryPayload(String budgetDimension) {
        if (budgetDimension == null || budgetDimension.isBlank()) {
            return null;
        }
        ObjectNode payload = SHARED_OBJECT_MAPPER.createObjectNode();
        payload.put("budgetDimension", budgetDimension);
        return payload.toString();
    }
    private static Integer budgetConsumedFrom(Object usagePayload) {
        if (!(usagePayload instanceof Map<?, ?> envelope)) {
            return null;
        }
        if (!(envelope.get("usage") instanceof Map<?, ?> usage)) {
            return null;
        }
        Object value = usage.get("budgetConsumed");
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
    private void writeUsageEvent(ChatRun run, Object usagePayload) {
        if (!(usagePayload instanceof Map<?, ?> envelope) || envelope.isEmpty()) {
            return;
        }
        if (envelope.get("usage") == null) {
            return;
        }
        Map<String, Object> eventPayload = new HashMap<>();
        eventPayload.put("usage", envelope.get("usage"));
        eventStoreService.append(run.getSessionId(), run.getWorkspaceId(), run.getUserId(),
                "llm.usage", eventPayload, run.getId().toString());
        Map<?, ?> usage = envelope.get("usage") instanceof Map<?, ?> u ? u : Map.of();
        logger.info("[LIFECYCLE] service=cp event=llm_usage_persisted runId={} source={} inputTokens={} cacheReadInputTokens={} totalTokens={} budgetConsumed={} accounting={} cost={} costSource={}",
                run.getId(), usage.get("source"), usage.get("inputTokens"), usage.get("cacheReadInputTokens"),
                usage.get("totalTokens"), usage.get("budgetConsumed"), usage.get("budgetAccounting"),
                usage.get("cost"), usage.get("costSource"));
    }
    private void settleStrandedInvocationsAfterCommit(String runId, TerminalRequest request) {
        String targetStatus;
        if ("cancelled".equals(request.status())) {
            targetStatus = McpInvocation.STATUS_CANCELLED;
        } else if ("ambiguous".equals(request.status())) {
            targetStatus = McpInvocation.STATUS_UNKNOWN;
        } else {
            targetStatus = McpInvocation.STATUS_FAILED;
        }
        String errorCode = request.errorCode() == null ? "RUN_TERMINAL" : request.errorCode();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    int settled = mcpInvocationService.settleStrandedForRun(runId, targetStatus, errorCode);
                    if (settled > 0) {
                        logger.info("[LIFECYCLE] service=cp event=mcp_invocations_reconciled runId={} settled={} status={}",
                                runId, settled, targetStatus);
                    }
                } catch (RuntimeException error) {
                    logger.warn("[LIFECYCLE] service=cp event=mcp_invocation_reconcile_failed runId={} error={}",
                            runId, error.getMessage(), error);
                }
            }
        });
    }
    private void releaseGovernorSlotsOnCommit(String runId) {
        try {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    governor.releaseRun(runId);
                }
            });
        } catch (RuntimeException error) {
            logger.warn("[LIFECYCLE] service=cp event=governor_slot_release_registration_failed runId={} error={}",
                    runId, error.getMessage());
        }
    }
    private void upsertChildTerminalInbox(UUID parentSessionId, UUID childSessionId, UUID childRunId,
                                          String state) {
        String payload = "{\"sessionId\":\"" + childSessionId + "\",\"runId\":\"" + childRunId
                + "\",\"state\":\"" + state + "\"}";
        inboxes.upsertChildTerminal(UUID.randomUUID(), parentSessionId, childRunId, payload);
        logger.debug("[LIFECYCLE] service=cp event=derived_inbox_upserted runId={} parentSessionId={} state={}",
                childRunId, parentSessionId, state);
    }
    private static String inboxState(TerminalRequest request) {
        if (request.terminalOutcome() != null) {
            return request.terminalOutcome();
        }
        return switch (request.status()) {
            case "succeeded" -> "success";
            case "partial" -> "partial";
            case "failed" -> "error";
            case "cancelled" -> "cancelled";
            case "ambiguous" -> "ambiguous";
            default -> throw new IllegalArgumentException(
                    "Unsupported terminal status for Inbox payload: " + request.status());
        };
    }
    private void publishDerivedStateAfterCommit(UUID parentSessionId, UUID childSessionId, UUID childRunId,
                                                String state, Instant terminalAt) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                Map<String, String> payload = new LinkedHashMap<>();
                payload.put("sessionId", childSessionId.toString());
                payload.put("runId", childRunId.toString());
                payload.put("state", state);
                payload.put("at", terminalAt.toString());
                try {
                    boolean delivered = sseEmitters.send(parentSessionId.toString(),
                            EventKeys.DERIVED_STATE_CHANGED.key(), payload);
                    logger.info("[LIFECYCLE] service=cp event=derived_state_terminal_hint parentSessionId={} "
                                    + "childRunId={} delivered={}", parentSessionId, childRunId, delivered);
                } catch (RuntimeException error) {
                    logger.warn("[LIFECYCLE] service=cp event=derived_state_sse_failed runId={} parentSessionId={}",
                            childRunId, parentSessionId, error);
                }
            }
        });
    }
    private void requestCheckpointAfterCommit(String runId) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    checkpoints.requestCapture(runId);
                } catch (RuntimeException error) {
                    logger.warn("[LIFECYCLE] service=cp event=terminal_checkpoint_trigger_failed runId={} error={}",
                            runId, error.getMessage(), error);
                }
            }
        });
    }
    private void requestRunScopeClosureAfterCommit(String runId) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    jobScopeClosureService.closeRunScope(runId);
                } catch (RuntimeException error) {
                    logger.warn("[LIFECYCLE] service=cp event=job_scope_run_close_failed runId={} error={}",
                            runId, error.getMessage(), error);
                }
            }
        });
    }
    private void reconcileTransportAttemptsAfterCommit(String runId, Instant terminalAt) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    int reconciled = transportAttempts.reconcileRunAfterTerminal(runId, terminalAt);
                    if (reconciled > 0) {
                        logger.info("[LIFECYCLE] service=cp event=transport_attempts_partial_after_terminal "
                                        + "runId={} count={}",
                                runId, reconciled);
                    }
                } catch (RuntimeException error) {
                    logger.warn("[LIFECYCLE] service=cp event=transport_attempts_after_commit_reconcile_failed "
                                    + "runId={} failureType={}",
                            runId, error.getClass().getName());
                }
            }
        });
    }
    private CpApiException terminalInvariant(String detail, UUID runId) {
        logger.error("[LIFECYCLE] service=cp event=terminal_invariant_failed runId={} detail={}", runId, detail);
        return new CpApiException(HttpStatus.CONFLICT, "RUN_TERMINAL_INVARIANT_VIOLATION", detail);
    }
    private static UUID parseWaiting(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
    static boolean isTerminalStatus(String status) {
        return List.of("succeeded", "partial", "failed", "cancelled", "ambiguous").contains(status);
    }
}
