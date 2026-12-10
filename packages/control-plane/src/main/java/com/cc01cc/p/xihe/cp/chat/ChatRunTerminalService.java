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

/**
 * The only CP owner that commits a ChatRun terminal state.
 *
 * <p>PLAN-0464: the ChatRun row is the single root. This service no longer
 * writes only the ChatRun terminal transition, its
 * {@code chat_run_history} row, the spawn waiting-link settlement, the Inbox
 * notice and (when the relay supplied it) the {@code llm.usage} ContextEvent,
 * all in one transaction.</p>
 */
@Service
public class ChatRunTerminalService {
    private static final Logger logger = LoggerFactory.getLogger(ChatRunTerminalService.class);
    private static final String TERMINAL_APPLICATION_NAME_PREFIX = "xihe-terminal-";
    /** PLAN-0492: payload-only serializer for the safe terminal history facts. */
    private static final ObjectMapper SHARED_OBJECT_MAPPER = new ObjectMapper();

    /** Who owned the terminal write; also selects the history event type. */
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
            /** Relay in-memory usage payload (cost-enriched) or {@code null}. */
            Object usagePayload,
            /**
             * PLAN-0492: exhausted run-budget dimension (turns/elapsed_seconds/tokens)
             * when the run converged via {@code RUN_BUDGET_EXHAUSTED}; recorded in the
             * durable history payload, {@code null} for every other terminal path.
             */
            String budgetDimension,
            /**
             * PLAN-0670 M2c / BL-293: the Agent's inbound truncation marker, parsed from the same
             * {@code done} payload that is relayed to the UI; persisted verbatim into
             * {@code chat_runs.context_truncation}. {@code null} = nothing was dropped (never {}).
             */
            JsonNode contextTruncation) {
        public TerminalRequest {
            expectedStatuses = expectedStatuses == null ? List.of() : List.copyOf(expectedStatuses);
        }

        /**
         * Convenience for every non-budget terminal path (recovery, reconciliation,
         * cancellation, follow-up dispatch): the canonical constructor keeps
         * {@code budgetDimension}/{@code contextTruncation} last and this overload supplies null.
         */
        public TerminalRequest(String runId, Collection<String> expectedStatuses, String status,
                               String terminalOutcome, String errorCode, String errorDetail,
                               int tokenCount, int assistantChars, TerminalSource source,
                               Object usagePayload) {
            this(runId, expectedStatuses, status, terminalOutcome, errorCode, errorDetail,
                    tokenCount, assistantChars, source, usagePayload, null, null);
        }

        /**
         * Budget-aware convenience for the non-relay terminal paths (cancellation / reconciliation /
         * recovery): they never carry an inbound truncation marker, so it stays null.
         */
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
    /**
     * PLAN-0660 T5.11: a terminal run must never leave a question waiting. Wired here (not in T5.9)
     * because questions only start existing with this batch's relay. Same ordering rule as
     * {@link ApprovalService}'s terminal expiry: the settle runs inside the winner's terminal
     * transaction, so a rolled-back termination rolls the settle back too.
     */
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

    /**
     * task-2279: optional so the large historical constructor surface in tests stays valid.
     * Production always supplies it; without it the terminal write is unchanged.
     */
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
            // PLAN-0648 task-34: the terminal choke point also signals run termination to the wake
            // fan-out (`ChatRunTerminalizedEvent`); until now nothing published it, so every awaiter
            // sat until its timeout and starved later rounds on the per-session executor.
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
        // task-2279: the child summary/error/state belongs to the SAME terminal transaction as
        // the ChatRun transition. A lost after-commit event can no longer erase a child result.
        if (childJoins != null) {
            childJoins.settleTerminal(runId.toString(), run.getAssistantMessageId(),
                    request.status(), request.errorCode());
        }
        publishChatRunTerminal(run, session, terminalAt);

        // PLAN-0670 M2c / BL-293: persist the inbound truncation marker that CP already relayed to
        // the UI. It is the SAME parsed done payload, not a re-read/re-derivation (BL-293 hardening);
        // `run` is managed here, so the dirty field is flushed with the terminal transaction. NULL
        // stays NULL when the run did not truncate — never write an empty object or all-zero stats.
        run.setContextTruncation(request.contextTruncation());

        // PLAN-0622 D28: the chat admission path borrows governor slots on the request thread; the
        // terminal owner that wins this write releases them, whichever path produced the terminal
        // state (stream end, cancellation, reconciliation, restart recovery).
        releaseGovernorSlotsOnCommit(request.runId());

        approvalService.expirePendingForTerminalRun(runId.toString(), request.status());
        // PLAN-0660 T5.11: the question counterpart — same transaction, same terminal winner. A run
        // that ends (or is cancelled) must not leave a question that can never be answered; the
        // settle itself is pending-only and idempotent, so a replay changes nothing.
        userQuestionService.cancelPendingForTerminalRun(runId, request.status());

        // task-101 (B): the budget-charged amount rides in the SAME usage envelope as the
        // real counts. `run` is managed here, so the dirty field flushes with the terminal
        // transaction. Absent key => leave NULL (unknown), never 0.
        run.setBudgetConsumed(budgetConsumedFrom(request.usagePayload()));
        historyWriter.append(request.source().eventType(), request.source().source(), "system",
                runId, sessionId, fromStatus, request.status(), request.terminalOutcome(),
                request.errorCode(), budgetHistoryPayload(request.budgetDimension()));
        writeUsageEvent(run, request.usagePayload());
        if (parentLink != null && !parentLink.missing()) {
            settleWaitingLink(run);
            // PLAN-0407 T2.6b: Inbox business key is the last lock/write of this
            // transaction (design #45); an Inbox failure rolls back ChatRun
            // terminal status, terminal_at, waiting link and history.
            upsertChildTerminalInbox(parentLink.sessionId(), sessionId, runId, inboxState(request));
            publishDerivedStateAfterCommit(parentLink.sessionId(), sessionId, runId,
                    inboxState(request), run.getTerminalAt());
        } else if (parentLink != null) {
            logger.warn("[LIFECYCLE] service=cp event=derived_parent_missing runId={} parentSessionId={} parentRunId={}",
                    runId, parentLink.sessionId(), parentLink.runId());
        }

        followUpQueueService.settleTerminal(sessionId.toString(), runId.toString(), request.status());
        // PLAN-0528: guidance pending → terminal_expired inside the same terminal
        // transaction (spec §2 invariant), mirroring the Follow-up settle.
        chatRunGuidanceService.settleTerminal(runId);
        requestCheckpointAfterCommit(runId.toString());
        // PLAN-0464 T1.2 (review round-1 #1): the run-scope Job收口 trigger is
        // now owned by the Chat terminal path. Both are best-effort after commit (Runtime is remote).
        requestRunScopeClosureAfterCommit(runId.toString());
        settleStrandedInvocationsAfterCommit(runId.toString(), request);
        reconcileTransportAttemptsAfterCommit(runId.toString(), terminalAt);
        publishRunTerminalizedAfterCommit(sessionId, runId, request.status(), request.terminalOutcome());
        return new TerminalResult(Outcome.COMMITTED, request.status());
    }

    /**
     * PLAN-0648 task-34: the run-terminated signal every waiter listens for. Publishing here (the
     * single terminal choke point) is what makes "wait for the woken run" terminate at all; a
     * consumer that missed the event (registered late) still reconciles from the row state.
     */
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

    /**
     * D-1980 / task-1710: the durable {@code chat.run.terminal} fact shares the terminal CAS
     * transaction, so a crash after commit leaves a recoverable event and a failed insert rolls the
     * status back. The in-process {@link ChatRunTerminalizedEvent} remains a separate observer hint.
     */
    private void publishChatRunTerminal(ChatRun run, Session session, Instant terminalAt) {
        String workspaceId = run.getWorkspaceId();
        if (workspaceId == null || workspaceId.isBlank()) {
            // trigger_events is workspace-scoped; a workspace-less (pure-chat) run has no tenant
            // boundary to publish into, so it keeps today's terminal behaviour without an event.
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

    /**
     * The event carries the structural parent when one exists: a wake run's durable wake edge
     * ({@code chat_runs.parent_run_id}) or the spawn round that owns this run
     * ({@code chat_runs.waiting_on_run_id}). A reused child Session keeps its creation lineage in
     * {@code sessions.spawned_from_run_id}, but each later run is spawned by a different round.
     */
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

    /**
     * PLAN-0464 T2.1: the waiting link is read from the child run row itself.
     * Lock order (task-85): parent Session → child Session → parent Run → child Run — every
     * Session row before every chat_runs row, tree-wide. The child Session lock used to be taken
     * by {@link #terminalize} *after* this method had already locked the parent Run; the wake path
     * (WakeDispatchService, which locks the parent Run and then the child Session row through the
     * event-sequence lock) inverted that order and the spawn path deadlocked with SQLSTATE 40P01.
     *
     * <p>A non-terminal spawn child MUST carry the link: {@code
     * createSpawnFromParent} writes it in the same transaction as the run, so a
     * missing link is an invariant breach (the terminal transaction rolls back
     * rather than silently skipping the parent settle and the derived Inbox
     * notice). The link is never backfilled (design 风险画像), which is why this
     * is enforced as a hard invariant instead of a legacy fallback read.</p>
     */
    private ParentLink lockParentLink(Session childSessionLocator, UUID childRunId) {
        if (!Session.KIND_SPAWN.equals(childSessionLocator.getKind())) {
            return null;
        }
        ChatRun childLocator = chatRuns.findById(childRunId).orElse(null);
        if (childLocator != null && !ChatRun.ORIGIN_SPAWN.equals(childLocator.getOrigin())) {
            // A spawn Session is reusable: only the spawn-origin run owns a join edge to the
            // round that started it. Later user/scheduled/wake runs are ordinary runs in that
            // Session and must terminate independently.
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
            // Already settled (replay/duplicate settle) — LOST, not an invariant breach.
            return new ParentLink(creationParentSessionId, creationParentRunId, null, false, true, childStatus);
        }
        UUID waitingOnRunId = parseWaiting(childLocator.getWaitingOnRunId());
        UUID waitingToolCallId = parseWaiting(childLocator.getWaitingToolCallId());
        if (waitingOnRunId == null || waitingToolCallId == null) {
            throw terminalInvariant("Spawn child is missing its waiting link", childRunId);
        }

        // task-2130: a reused child opens a new run in the SAME Session, so its creation
        // provenance keeps naming the round that created the Session while this run's waiting
        // link names the round that spawned it. The waiting link is the join edge for this run;
        // requiring it to equal spawned_from_run_id made every second round unterminalizable.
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

        // task-85 (lock order): every Session row is locked BEFORE any chat_runs row, tree-wide.
        // The child Session lock used to be taken by terminalize() only *after* this method had
        // already locked the parent Run, and the wake path (WakeDispatchService) asks for the child
        // Session row after taking the parent Run — two opposite orders on the same pair of rows,
        // which deadlocked the spawn path with SQLSTATE 40P01. A replay (already-terminal child)
        // returned above, so this never adds a lock to the LOST fast path; terminalize() re-locks
        // the same row afterwards and simply finds it held.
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
        // The spawn_agent binding is proven when the spawn transaction writes the
        // link (ChatSubmissionService validates the invocation before writing),
        // so terminal only re-checks domain provenance.
        return new ParentLink(parentSessionId, parentRunId, waitingToolCallId, false, false, null);
    }

    /** Clears the child run waiting link inside the terminal transaction. */
    private void settleWaitingLink(ChatRun run) {
        if (run.getWaitingOnRunId() == null && run.getWaitingToolCallId() == null) {
            return;
        }
        run.setWaitingOnRunId(null);
        run.setWaitingToolCallId(null);
        chatRuns.save(run);
        logger.debug("[LIFECYCLE] service=cp event=run_waiting_link_settled runId={}", run.getId());
    }

    /**
     * PLAN-0492 T2.2: the durable history payload carries the exhausted budget
     * dimension (safe machine-readable value only); every other terminal path
     * keeps {@code null} so the payload contract stays unchanged.
     */
    private static String budgetHistoryPayload(String budgetDimension) {
        if (budgetDimension == null || budgetDimension.isBlank()) {
            return null;
        }
        ObjectNode payload = SHARED_OBJECT_MAPPER.createObjectNode();
        payload.put("budgetDimension", budgetDimension);
        return payload.toString();
    }

    /**
     * PLAN-0464 T1.4: the terminal transition writes the {@code llm.usage}
     * ContextEvent from the relay's in-memory usage payload — the same input the
     * retired {@code llm_usage} extension used. No usage data (recovery /
     * CP_RESTARTED / cancel without a relay) writes no event.
     */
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

    /**
     * PLAN-0463 handoff gap 2: gate-created invocations whose relay was lost stay
     * {@code active}; the terminal transition is their reconciliation point.
     *
     * <p>PLAN-0510（2026-10-16 用户裁定 甲）：Run 中止于 {@code ambiguous}（如
     * {@code CP_RESTARTED}）时，搁置副作用的"是否发生"未知，必须收敛为
     * {@link McpInvocation#STATUS_UNKNOWN} 而非 {@code failed}——把"未知"记成"失败"会
     * 破坏 fail-closed 设计赖以区分的语义（spec 矩阵要求 transport-unknown 为 ambiguous）。</p>
     */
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

    /**
     * PLAN-0622 D28: release the governor slots a chat admission borrowed for this run.
     *
     * <p>Registered after commit so a rolled-back transition never frees a slot that is still in
     * use. {@code releaseRun} is idempotent, so a cancellation callback racing the stream terminal
     * cannot drive the outstanding count negative (R3).</p>
     */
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

    /** PLAN-0407 T2.6b: one notice per (parent Session, child_terminal, child run), same transaction. */
    private void upsertChildTerminalInbox(UUID parentSessionId, UUID childSessionId, UUID childRunId,
                                          String state) {
        String payload = "{\"sessionId\":\"" + childSessionId + "\",\"runId\":\"" + childRunId
                + "\",\"state\":\"" + state + "\"}";
        inboxes.upsertChildTerminal(UUID.randomUUID(), parentSessionId, childRunId, payload);
        logger.debug("[LIFECYCLE] service=cp event=derived_inbox_upserted runId={} parentSessionId={} state={}",
                childRunId, parentSessionId, state);
    }

    /** payload_pointer.state is the terminalOutcome wire enum {success,error,partial,ambiguous,cancelled}. */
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

    /** SSE is only a post-commit refresh hint; the Inbox row remains authoritative. */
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
                    // The parent page owns the derived-state view; the payload identifies the child run.
                    boolean delivered = sseEmitters.send(parentSessionId.toString(),
                            EventKeys.DERIVED_STATE_CHANGED.key(), payload);
                    // task-21：把「发出→收到→处理」三段对得上的发送日志（与 spawn hint 那条对齐）。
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

    /** Unparsable waiting-link values are treated exactly like a missing link. */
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
