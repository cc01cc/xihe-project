package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.chat.entity.ApprovalHistory;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.node.ObjectNode;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.mcp.proxy.ToolCatalogMetadata;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.policy.LayeredPolicyResolver;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyRevision;
import com.cc01cc.p.xihe.cp.policy.ReusePolicy;
import com.cc01cc.p.xihe.cp.policy.SessionApprovalMode;
import com.cc01cc.p.xihe.cp.policy.SessionPolicyState;
import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.event.EventKeys;
import com.cc01cc.p.xihe.cp.logging.LogRedactor;
import com.cc01cc.p.xihe.cp.mcp.PreviewLimits;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class ApprovalService {
    public static final long DEFAULT_GATE_TTL_SECONDS = 300;


    private static final Logger logger = LoggerFactory.getLogger(ApprovalService.class);
    private static final List<String> REPLAYABLE_STATES = List.of("pending", "dispatching", "dispatch_unknown");
    private static final List<String> ACTIONABLE_SUMMARY_STATES = List.of("pending", "dispatch_unknown");
    private static final List<String> TERMINAL_EXPIRABLE_STATES = List.of("pending", "dispatch_unknown");
    private static final int MAX_ACTION_LENGTH = 512;
    private static final int MAX_DETAILS_LENGTH = 512;
    private static final int MAX_ARGUMENTS_HASH_LENGTH = 96;
    /** One decision may release/reject at most this many session peers (serial Agent HTTP bound). */
    private static final int MAX_PROPAGATION_PER_DECISION = 20;
    /**
     * task-2185: bounded decision relay. The user's decision is already durable before any
     * Agent call; a transient Agent failure must not turn the row back into an actionable ask.
     */
    private static final int RESPOND_MAX_ATTEMPTS = 3;
    private static final long RESPOND_BACKOFF_BASE_MILLIS = 500L;
    /** task-2185: identical run+tool+arguments decisions inside this window are not re-asked. */
    private static final long GATE_DEDUPE_WINDOW_SECONDS = 30;
    // PLAN-292 M1: canonical form must byte-match the Agent's
    // json.dumps(obj, ensure_ascii=False, sort_keys=True, separators=(",", ":")).
    private static final String HASH_ALGORITHM = "SHA-256";

    /** task-161：排水重放把 parked run 换回 running 时的 lease TTL（与 ChatSubmissionService 同口径）。 */
    private static final java.time.Duration LEASE_TTL = java.time.Duration.ofMinutes(10);

    private final ChatApprovalRepository approvalRepository;
    private final ChatRunRepository chatRunRepository;
    private final ApprovalAgentClient agentClient;
    private final ObjectMapper objectMapper;
    private final ObjectMapper canonicalMapper;
    private final ApprovalHistoryWriter historyWriter;
    private final ApprovalGrantWriter grantWriter;
    private final AuditLogger audit;
    private final ApprovalPolicySummary policySummary;
    private final ApprovalPendingStore pendingStore;
    private final SessionPolicyState sessionPolicyState;
    private final SessionApprovalMode sessionApprovalMode;
    private final PolicyRevision policyRevision;
    private final WorkspaceRepository workspaceRepository;
    private final AnswererChain answererChain;
    private final TriggerEventPublisher triggerEvents;
    /** PLAN-0676 T3（BL-333）：审批已决后向会话 SSE 广播，多标签页/多浏览器据此撤卡。 */
    private final SseEmitterManager sseManager;
    /** task-161 / D-1786 面 B：决定执行前的恢复槽申请；拿不到则整单决定入队。 */
    private final ChatRunDispatchQueueService dispatchQueueService;
    /** task-161：排水重放时把 parked（queued）run 换回 running 需要换发 lease。 */
    private final com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService identity;
    /** task-2283: read-side applicant label; the durable row keeps the applicant's principal id. */
    private final UserRepository userRepository;
    /** task-2185: the relay runs off the user request thread. */
    private final Executor respondExecutor;
    private final boolean ownsRespondExecutor;
    /**
     * task-2185: short-window gate dedupe. Keyed by runId + tool + a normalized argument
     * fingerprint (absent/null `cwd` folds to ".", so a model retry cannot re-open the same ask).
     * Bounded opportunistically: stale entries are pruned on insert.
     */
    private static final int GATE_DEDUPE_MAX_ENTRIES = 4096;
    private final Map<String, GateDedupeEntry> gateDedupe = new ConcurrentHashMap<>();

    private record GateDedupeEntry(String requestId, long createdAtMillis, long decidedAtMillis) {
        GateDedupeEntry decided(long atMillis) {
            return new GateDedupeEntry(requestId, createdAtMillis, atMillis);
        }
    }

    @Autowired
    public ApprovalService(ChatApprovalRepository approvalRepository,
                           ChatRunRepository chatRunRepository,
                           ApprovalAgentClient agentClient,
                           ObjectMapper objectMapper,
                           ApprovalHistoryWriter historyWriter,
                           ApprovalGrantWriter grantWriter,
                           AuditLogger audit,
                           ApprovalPolicySummary policySummary,
                           ApprovalPendingStore pendingStore,
                           SessionPolicyState sessionPolicyState,
                           SessionApprovalMode sessionApprovalMode,
                           PolicyRevision policyRevision,
                           WorkspaceRepository workspaceRepository,
                           AnswererChain answererChain,
                           TriggerEventPublisher triggerEvents,
                           SseEmitterManager sseManager,
                           ChatRunDispatchQueueService dispatchQueueService,
                           com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService identity,
                           UserRepository userRepository) {
        this(approvalRepository, chatRunRepository, agentClient, objectMapper, historyWriter,
                grantWriter, audit, policySummary, pendingStore, sessionPolicyState,
                sessionApprovalMode, policyRevision, workspaceRepository, answererChain,
                triggerEvents, sseManager, dispatchQueueService, identity,
                userRepository, Executors.newVirtualThreadPerTaskExecutor(), true);
    }

    /** Test seam: a direct executor keeps legacy assertions deterministic. */
    ApprovalService(ChatApprovalRepository approvalRepository,
                    ChatRunRepository chatRunRepository,
                    ApprovalAgentClient agentClient,
                    ObjectMapper objectMapper,
                    ApprovalHistoryWriter historyWriter,
                    ApprovalGrantWriter grantWriter,
                    AuditLogger audit,
                    ApprovalPolicySummary policySummary,
                    ApprovalPendingStore pendingStore,
                    SessionPolicyState sessionPolicyState,
                    SessionApprovalMode sessionApprovalMode,
                    PolicyRevision policyRevision,
                    WorkspaceRepository workspaceRepository,
                    AnswererChain answererChain,
                    TriggerEventPublisher triggerEvents,
                    SseEmitterManager sseManager,
                    ChatRunDispatchQueueService dispatchQueueService,
                    com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService identity,
                    Executor respondExecutor) {
        this(approvalRepository, chatRunRepository, agentClient, objectMapper, historyWriter,
                grantWriter, audit, policySummary, pendingStore, sessionPolicyState,
                sessionApprovalMode, policyRevision, workspaceRepository, answererChain,
                triggerEvents, sseManager, dispatchQueueService, identity, null,
                respondExecutor, false);
    }

    /** Test seam for the applicant display-name lookup. */
    ApprovalService(ChatApprovalRepository approvalRepository,
                    ChatRunRepository chatRunRepository,
                    ApprovalAgentClient agentClient,
                    ObjectMapper objectMapper,
                    ApprovalHistoryWriter historyWriter,
                    ApprovalGrantWriter grantWriter,
                    AuditLogger audit,
                    ApprovalPolicySummary policySummary,
                    ApprovalPendingStore pendingStore,
                    SessionPolicyState sessionPolicyState,
                    SessionApprovalMode sessionApprovalMode,
                    PolicyRevision policyRevision,
                    WorkspaceRepository workspaceRepository,
                    AnswererChain answererChain,
                    TriggerEventPublisher triggerEvents,
                    SseEmitterManager sseManager,
                    ChatRunDispatchQueueService dispatchQueueService,
                    com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService identity,
                    UserRepository userRepository,
                    Executor respondExecutor) {
        this(approvalRepository, chatRunRepository, agentClient, objectMapper, historyWriter,
                grantWriter, audit, policySummary, pendingStore, sessionPolicyState,
                sessionApprovalMode, policyRevision, workspaceRepository, answererChain,
                triggerEvents, sseManager, dispatchQueueService, identity, userRepository,
                respondExecutor, false);
    }

    private ApprovalService(ChatApprovalRepository approvalRepository,
                            ChatRunRepository chatRunRepository,
                            ApprovalAgentClient agentClient,
                            ObjectMapper objectMapper,
                            ApprovalHistoryWriter historyWriter,
                            ApprovalGrantWriter grantWriter,
                            AuditLogger audit,
                            ApprovalPolicySummary policySummary,
                            ApprovalPendingStore pendingStore,
                            SessionPolicyState sessionPolicyState,
                            SessionApprovalMode sessionApprovalMode,
                            PolicyRevision policyRevision,
                            WorkspaceRepository workspaceRepository,
                            AnswererChain answererChain,
                            TriggerEventPublisher triggerEvents,
                            SseEmitterManager sseManager,
                            ChatRunDispatchQueueService dispatchQueueService,
                            com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService identity,
                            UserRepository userRepository,
                            Executor respondExecutor,
                            boolean ownsRespondExecutor) {
        this.approvalRepository = approvalRepository;
        this.chatRunRepository = chatRunRepository;
        this.agentClient = agentClient;
        this.objectMapper = objectMapper;
        this.canonicalMapper = objectMapper.rebuild()
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                .build();
        this.historyWriter = historyWriter;
        this.grantWriter = grantWriter;
        this.audit = audit;
        this.policySummary = policySummary;
        this.pendingStore = pendingStore;
        this.sessionPolicyState = sessionPolicyState;
        this.sessionApprovalMode = sessionApprovalMode;
        this.policyRevision = policyRevision;
        this.workspaceRepository = workspaceRepository;
        this.answererChain = answererChain;
        this.triggerEvents = triggerEvents;
        this.sseManager = sseManager;
        this.dispatchQueueService = dispatchQueueService;
        this.identity = identity;
        this.userRepository = userRepository;
        this.respondExecutor = respondExecutor;
        this.ownsRespondExecutor = ownsRespondExecutor;
    }

    @PreDestroy
    void shutdownRespondExecutor() {
        if (ownsRespondExecutor && respondExecutor instanceof ExecutorService service) {
            service.shutdownNow();
        }
    }

    /**
     * PLAN-0470 (decision #18): bounded read of decided approvals for Context
     * constraint extraction — the Context summary path never touches
     * {@link ChatApprovalRepository} directly.
     */
    public record DecidedApprovalView(String tool, String action, String state, Boolean approved) {}

    @Transactional(readOnly = true)
    public List<DecidedApprovalView> listDecidedForConstraints(String sessionId) {
        return approvalRepository
                .findBySessionIdAndStateInOrderByCreatedAtDesc(
                        sessionId, List.of("approved", "rejected", "expired"))
                .stream()
                .map(row -> new DecidedApprovalView(
                        row.getTool(), row.getAction(), row.getState(), row.getApproved()))
                .toList();
    }

    /**
     * Convenience overload for the **Agent-relay** path: an approval request that reached CP from
     * the Agent's event stream (model-initiated {@code request_approval}). Gate-created rows must
     * use the explicit-origin overload so the durable row records {@link ChatApproval#ORIGIN_CP_GATE}
     * (PLAN-0337 V25: the two paths used to converge into indistinguishable rows).
     */
    @Transactional
    public ChatApproval recordPending(Map<?, ?> payload, String expectedSessionId, String expectedRunId,
                                      String userId, String workspaceId) {
        return recordPending(payload, expectedSessionId, expectedRunId, userId, workspaceId,
                ChatApproval.ORIGIN_AGENT_RELAY);
    }

    @Transactional
    public ChatApproval recordPending(Map<?, ?> payload, String expectedSessionId, String expectedRunId,
                                      String userId, String workspaceId, String origin) {
        String requestId = required(payload, "requestId");
        String runId = optional(payload, "runId", expectedRunId);
        String sessionId = optional(payload, "sessionId", expectedSessionId);
        if (!expectedRunId.equals(runId) || !expectedSessionId.equals(sessionId)) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_ID_MISMATCH",
                    "Agent approval event does not match the active chat run");
        }
        ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow(() -> new CpApiException(
                HttpStatus.BAD_GATEWAY, "AGENT_EVENT_ID_MISMATCH", "Approval event references an unknown chat run"));
        if (!userId.equals(run.getUserId()) || !workspaceId.equals(run.getWorkspaceId())
                || !sessionId.equals(run.getSessionId())) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_ID_MISMATCH",
                    "Agent approval event ownership does not match the active chat run");
        }
        String action = required(payload, "action");
        String details = optional(payload, "details", "");
        String argumentsHash = optional(payload, "argumentsHash", null);
        if (action.length() > MAX_ACTION_LENGTH || details.length() > MAX_DETAILS_LENGTH
                || (argumentsHash != null && argumentsHash.length() > MAX_ARGUMENTS_HASH_LENGTH)) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_INVALID",
                    "Approval request payload exceeds the size limit");
        }
        Instant expiresAt = parseExpiresAt(payload.get("expiresAt"));
        ChatApproval existing = approvalRepository.findById(UUID.fromString(requestId)).orElse(null);
        if (existing != null) {
            if (!runId.equals(existing.getRunId()) || !sessionId.equals(existing.getSessionId())
                    || !userId.equals(existing.getUserId()) || !workspaceId.equals(existing.getWorkspaceId())) {
                throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_ID_MISMATCH",
                        "Approval request identity changed for an existing requestId");
            }
            appendApprovalHistory(existing, ApprovalHistory.EVENT_REQUESTED, null, "pending",
                    null, null, approvalActor(existing), safeHistoryPreview(payload));
            return existing;
        }
        String tool = optional(payload, "tool", "request_approval");
        ChatApproval approval = new ChatApproval(
                requestId,
                runId,
                sessionId,
                userId,
                workspaceId,
                tool,
                action,
                details,
                "pending",
                expiresAt,
                argumentsHash);
        approval.setOrigin(origin);
        return applyAnswererChain(approval, payload, runId, requestId, run);
    }

    /**
     * T1.9 answerer seam (spec §3 ⑦/⑧, §12): every newly created ask goes through the chain
     * before it can become a durable row. {@code DEFER} keeps the human path — a pending row the
     * user can answer. Every other resolution (an all-UNAVAILABLE chain, an answerer DENY, or an
     * ALLOW this batch cannot dispatch) is recorded as an immediate fail-closed reject instead of
     * parking a pending row nobody can answer (decision #18).
     *
     * <p>Both creation paths converge here: the Agent-relay {@code recordPending} and the
     * gate-created {@code recordGatePending} (which delegates to it). Row identity, decision state
     * machine and audit semantics stay untouched; the chain only chooses between the existing
     * pending state and the existing rejected terminal state.</p>
     */
    private ChatApproval applyAnswererChain(ChatApproval approval, Map<?, ?> payload, String runId,
                                            String requestId, ChatRun run) {
        AnswererChain.Resolution resolution = answererChain.resolve(new ApprovalAnswerer.Ask(
                approval.getSessionId(), approval.getTool(), approval.getAction(), approval.getDetails()));
        if (resolution.outcome() == ApprovalAnswerer.Outcome.DEFER) {
            return storePending(approval, payload, runId, requestId, resolution, run);
        }
        return storeAnswererRejected(approval, payload, runId, requestId, resolution);
    }

    private ChatApproval storePending(ChatApproval approval, Map<?, ?> payload, String runId,
                                      String requestId, AnswererChain.Resolution resolution,
                                      ChatRun run) {
        ChatApproval saved = pendingStore.save(approval);
        String storedPolicy = null;
        try {
            storedPolicy = pendingStore.capturePolicySummary(
                    approval.getRequestId(), approval.getTool(), approval.getSessionId(),
                    approval.getUserId(), approval.getWorkspaceId());
        } catch (RuntimeException e) {
            logger.warn("[POLICY] approval_summary_failed failureType={}", e.getClass().getName());
        }
        approval.setPolicySummary(storedPolicy);
        if (saved != null) {
            saved.setPolicySummary(storedPolicy);
        }
        appendApprovalHistory(approval, ApprovalHistory.EVENT_REQUESTED, null, "pending",
                null, null, approvalActor(approval), safeHistoryPreview(payload));
        publishApprovalRequested(approval, run);
        recordAnswererAudit(approval, resolution, null);
        logger.info("[LIFECYCLE] service=cp event=chat_approval_pending requestId={} sessionId={} runId={} answerer={}",
                requestId, approval.getSessionId(), runId, resolution.answerer());
        return saved == null ? approval : saved;
    }

    /**
     * Publishes the durable fact in the pending row's transaction. A trigger insert failure
     * propagates and rolls the approval row back; there is no post-commit best-effort path.
     */
    private void publishApprovalRequested(ChatApproval approval, ChatRun run) {
        UUID workspaceId = UUID.fromString(approval.getWorkspaceId());
        TriggerTypes.ActorKind actorKind = run.getAgentPrincipalId() == null
                ? TriggerTypes.ActorKind.USER : TriggerTypes.ActorKind.AGENT;
        String actorId = run.getAgentPrincipalId() == null
                ? run.getUserId() : run.getAgentPrincipalId().toString();
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("requestId", approval.getRequestId().toString());
        payload.put("runId", approval.getRunId());
        payload.put("sessionId", approval.getSessionId());
        payload.put("tool", approval.getTool());
        payload.put("actionClass", approval.getAction());
        payload.put("expiresAt", approval.getExpiresAt().toString());
        triggerEvents.publish(new TriggerRecords.EventDraft(
                "approval.requested:" + approval.getRequestId(),
                TriggerTypes.EventType.APPROVAL_REQUESTED,
                workspaceId,
                TriggerTypes.SourceKind.APPROVAL,
                approval.getRequestId().toString(),
                actorKind,
                actorId,
                "approval",
                approval.getRequestId().toString(),
                null,
                TriggerTypes.Visibility.SESSION,
                Instant.now(),
                payload,
                approval.getRunId(),
                null,
                null,
                0));
    }

    /**
     * Immediate fail-closed reject of a chain resolution that cannot keep waiting. The row is
     * terminal from creation ({@code rejected} + {@code decisionKind=reject}) so no replay,
     * summary or decision path can ever surface it as actionable, and the approval-domain
     * history records both the creation and the decision in the approval domain.
     *
     * <p>An {@code ALLOW} is intentionally not honoured yet: auto-allow needs its Agent dispatch
     * wiring, which is not part of this seam. Until that exists it fails closed loudly rather
     * than parking the request.</p>
     */
    private ChatApproval storeAnswererRejected(ChatApproval approval, Map<?, ?> payload, String runId,
                                               String requestId, AnswererChain.Resolution resolution) {
        approval.setState("rejected");
        approval.setApproved(false);
        approval.setDecisionKind(ApprovalDecision.Kind.REJECT.wireName());
        approval.setDecidedAt(Instant.now());
        ChatApproval saved = pendingStore.save(approval);
        appendApprovalHistory(approval, ApprovalHistory.EVENT_REQUESTED, null, "pending",
                null, null, approvalActor(approval), safeHistoryPreview(payload));
        appendApprovalHistory(approval, ApprovalHistory.EVENT_DECIDED, "pending", "rejected",
                Boolean.FALSE, ApprovalDecision.Kind.REJECT.wireName(), "answerer", null);
        recordAnswererAudit(approval, resolution, "reject");
        notifyAnswererRejection(requestId, runId, resolution);
        if (resolution.outcome() == ApprovalAnswerer.Outcome.ALLOW) {
            logger.error("[LIFECYCLE] service=cp event=approval_answerer_allow_unwired requestId={}"
                            + " sessionId={} runId={} answerer={}",
                    requestId, approval.getSessionId(), runId, resolution.answerer());
        }
        logger.info("[LIFECYCLE] service=cp event=chat_approval_answerer_rejected requestId={}"
                        + " sessionId={} runId={} answerer={} outcome={}",
                requestId, approval.getSessionId(), runId, resolution.answerer(),
                resolution.outcome().name().toLowerCase(Locale.ROOT));
        return saved == null ? approval : saved;
    }

    /** Audit trail of the ask resolution: {@code answerer=user|auto_review|none} (spec §15). */
    private void recordAnswererAudit(ChatApproval approval, AnswererChain.Resolution resolution,
                                     String decision) {
        String detail = "answerer=" + resolution.answerer()
                + " outcome=" + resolution.outcome().name().toLowerCase(Locale.ROOT);
        if (decision != null) {
            detail = detail + " decision=" + decision;
        }
        audit.record(approval.getSessionId(), approval.getTool(), "approval_answerer", detail);
    }

    /**
     * Best-effort push of an immediate answerer rejection to a blocked Agent waiter. The relay
     * path registers its waiter keyed by this requestId, so without the notification the Agent
     * would block until TTL and report "expired". A failed notification must never corrupt the
     * terminal row: the rejection stays durable and only the lifecycle log records the failure.
     */
    private void notifyAnswererRejection(String requestId, String runId,
                                         AnswererChain.Resolution resolution) {
        try {
            agentClient.respond(requestId, false, ApprovalDecision.Kind.REJECT.wireName(),
                    resolution.reason());
        } catch (RuntimeException e) {
            logger.warn("[LIFECYCLE] service=cp event=approval_answerer_respond_failed requestId={}"
                            + " runId={} answerer={} failureType={}",
                    requestId, runId, resolution.answerer(), e.getClass().getName(), e);
        }
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> replayPending(String sessionId, String userId, String workspaceId) {
        return approvalRepository
                .findBySessionIdAndUserIdAndWorkspaceIdAndStateInOrderByCreatedAtAsc(sessionId, userId, workspaceId, REPLAYABLE_STATES)
                .stream()
                .filter(approval -> approval.getExpiresAt().isAfter(Instant.now()))
                .map(approval -> payloadFor(approval, true))
                .toList();
    }

    // PLAN-292 M3 (C2): run-scoped recovery view for GET /chat/runs/{runId} —
    // lets a refreshed or reconnected client re-render the pending approval
    // even when the SSE replay path is unavailable. Same fail-closed shape as
    // replayPending: expired rows are dropped, decisions are never fabricated.
    @Transactional(readOnly = true)
    public List<Map<String, Object>> findActiveForRun(String runId, String userId, String workspaceId) {
        return approvalRepository
                .findByRunIdAndStateIn(runId, REPLAYABLE_STATES)
                .stream()
                .filter(approval -> approval.getUserId().equals(userId)
                        && approval.getWorkspaceId().equals(workspaceId)
                        && approval.getExpiresAt().isAfter(Instant.now()))
                .map(approval -> payloadFor(approval, true))
                .toList();
    }

    /** Terminal ChatRuns cannot leave an unanswered approval that can be replayed or granted later. */
    @Transactional
    public int expirePendingForTerminalRun(String runId, String terminalStatus) {
        if (runId == null || runId.isBlank()) {
            return 0;
        }
        Instant now = Instant.now();
        int expired = 0;
        for (ChatApproval approval : approvalRepository.findByRunIdAndStateIn(
                runId, TERMINAL_EXPIRABLE_STATES)) {
            int changed = approvalRepository.expireUnresolvedForRunTerminal(approval.getRequestId(), now);
            if (changed != 1) {
                continue;
            }
            appendApprovalHistory(approval, ApprovalHistory.EVENT_EXPIRED, approval.getState(), "expired",
                    null, null, "system",
                    "{\"reason\":\"chat_run_terminal\",\"terminalStatus\":\"" + terminalStatus + "\"}");
            expired++;
        }
        if (expired > 0) {
            logger.info("[LIFECYCLE] service=cp event=run_pending_approvals_expired runId={} terminalStatus={} count={}",
                    runId, terminalStatus, expired);
        }
        return expired;
    }

    /**
     * PLAN-0328 M1 (spec §14, decision #23/#25): one decision entry point for the three grant tiers,
     * rejection with feedback, and the session propagation semantics.
     *
     * <p>Order of operations: validate/derive the grant → claim the row → materialize the rule
     * (session L4 or persistent L2/L3) → notify the Agent → mark decided → propagate
     * (allow → re-solve pending; reject → same-session reject). A rule-write failure leaves the row
     * in {@code dispatch_unknown} so an explicit retry can complete it — no silent half-grants.</p>
     */
    public Map<String, Object> decide(String requestId, String userId, String workspaceId, ApprovalDecision decision) {
        if (decision == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "decision is required");
        }
        ChatApproval approval = approvalRepository.findById(parseRequestId(requestId))
                .filter(row -> userId.equals(row.getUserId()) && workspaceId.equals(row.getWorkspaceId()))
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "APPROVAL_NOT_FOUND", "Approval request not found"));
        boolean approved = decision.kind().isApproved();
        Instant now = Instant.now();
        if (approval.getExpiresAt().isBefore(now) && !isTerminal(approval.getState())) {
            int marked = approvalRepository.markExpired(approval.getRequestId(), now);
            if (marked == 0) {
                throw new CpApiException(HttpStatus.CONFLICT, "APPROVAL_DECISION_IN_PROGRESS",
                        "Approval decision is already being dispatched");
            }
            appendApprovalHistoryQuietly(approval, ApprovalHistory.EVENT_EXPIRED,
                    approval.getState(), "expired", null, null, "system", null);
            returnRunFromAwaitingApproval(approval.getRunId());
            throw new CpApiException(HttpStatus.GONE, "APPROVAL_EXPIRED", "Approval request expired");
        }
        if (isTerminal(approval.getState())) {
            return idempotentTerminal(approval, decision, approved);
        }
        // PLAN-290 M0.4 dispatch_unknown reconciliation: a lost dispatch outcome is
        // retryable by an explicit user decision (no automatic replay). Re-entering
        // dispatching from dispatch_unknown is an atomic conditional update.
        if (!"pending".equals(approval.getState()) && !"dispatch_unknown".equals(approval.getState())) {
            throw new CpApiException(HttpStatus.CONFLICT, "APPROVAL_DECISION_IN_PROGRESS",
                    "Approval decision is already being dispatched");
        }
        // Derive and validate the grant before claiming the row: an invalid decision
        // (unclassified tool, bad layer) must leave the request pending and retryable.
        ApprovalGrantWriter.RulePlan plan = decision.kind().grantsRule()
                ? grantWriter.prepare(decision, approval.getTool(), userId, workspaceId)
                : null;
        String modeAtGrant = effectiveModeAtGrant(approval);
        long policyRevisionAtGrant = policyRevision.current();
        Integer sandboxGeneration = currentSandboxGeneration(workspaceId);
        String reuseScope = reuseScopeOf(decision);
        int claimed = approvalRepository.markDispatching(
                approval.getRequestId(), approved, modeAtGrant, reuseScope,
                policyRevisionAtGrant, sandboxGeneration, now);
        if (claimed == 0) {
            throw new CpApiException(HttpStatus.CONFLICT, "APPROVAL_DECISION_IN_PROGRESS",
                    "Approval decision is already being dispatched");
        }
        approval.setModeAtGrant(modeAtGrant);
        approval.setReuseScope(reuseScope);
        approval.setPolicyRevision(policyRevisionAtGrant);
        approval.setSandboxGeneration(sandboxGeneration);
        appendApprovalHistoryQuietly(approval, ApprovalHistory.EVENT_DISPATCHING,
                approval.getState(), "dispatching", null, null, "user", null);
        return decideAfterClaim(requestId, userId, workspaceId, decision, approval, plan,
                modeAtGrant);
    }

    /**
     * task-161：排水重放一个已入队的审批决定。
     *
     * <p>入队时 {@code decide} 已经走完「派生/校验 → markDispatching → history(dispatching)」，
     * 所以这里从 claim 之后接着做（不重新 claim：重放再 claim 会与已 dispatching 的行冲突）。
     * 决策前提不变（同 userId/workspaceId），因此重放不重验身份：队列项由本人请求产生且
     * 只在内存里，重启即消失（证据 §7.3）。</p>
     */
    public Map<String, Object> replayQueuedDecision(String requestId, String userId, String workspaceId,
                                                     ApprovalDecision decision) {
        ChatApproval approval = approvalRepository.findById(parseRequestId(requestId))
                .filter(row -> userId.equals(row.getUserId()) && workspaceId.equals(row.getWorkspaceId()))
                .orElse(null);
        if (approval == null || !"dispatching".equals(approval.getState())) {
            // 行已被其它路径收口（过期/连坐/重放重复）：队列项作废，不重复执行。
            logger.info("[LIFECYCLE] service=cp event=chat_approval_replay_skipped requestId={} state={}",
                    requestId, approval == null ? "gone" : approval.getState());
            return Map.of("status", "skipped", "requestId", requestId);
        }
        try {
            resumeParkedRun(approval.getRunId());
            ApprovalGrantWriter.RulePlan plan = decision.kind().grantsRule()
                    ? grantWriter.prepare(decision, approval.getTool(), userId, workspaceId)
                    : null;
            return decideAfterClaim(requestId, userId, workspaceId, decision, approval, plan,
                    approval.getModeAtGrant());
        } catch (CpApiException e) {
            // 与首个路径同语义：domain 错误留 dispatch_unknown 可重试，并向上抛给排水记录。
            approvalRepository.markDispatchUnknown(approval.getRequestId(), e.getCode(), Instant.now());
            appendApprovalHistoryQuietly(approval, ApprovalHistory.EVENT_DISPATCH_UNKNOWN,
                    "dispatching", "dispatch_unknown", null, null, "system", e.getCode());
            throw e;
        }
    }

    /** task-161：parked（queued）run 在重放决定时换回 running 并换发 lease。 */
    private void resumeParkedRun(String runId) {
        int updated = chatRunRepository.resumeQueuedRun(java.util.UUID.fromString(runId),
                identity.instanceId().toString(), Instant.now().plus(LEASE_TTL));
        if (updated == 0) {
            logger.info("[LIFECYCLE] service=cp event=chat_approval_replay_run_not_queued runId={}", runId);
        }
    }

    /**
     * task-161：{@code decide} 的 claim 之后半段（规则物化 → markDecided → returnRun →
     * 广播 → 异步 respond → propagate → 响应）。首个路径与排水重放共用，保证「同一个决定只有一套执行逻辑」。
     *
     * <p>task-2185：用户决定先落库。{@code markDecided} 必须发生在任何 Agent HTTP 之前，
     * 这样 UI 的 {@code decided_at} 不受 Agent 超时影响；respond 失败只留告警与可重试记录，
     * 绝不回滚已落库的决定。</p>
     */
    private Map<String, Object> decideAfterClaim(String requestId, String userId, String workspaceId,
                                                 ApprovalDecision decision, ChatApproval approval,
                                                 ApprovalGrantWriter.RulePlan plan, String modeAtGrant) {
        boolean approved = decision.kind().isApproved();
        // task-161 / D-1786 面 B：执行前的恢复槽申请。拿不到槽 ⇒ 整单决定入队（行保持
        // dispatching = 「决定已作出、待执行」的事实），由 ChatRunTerminalizedEvent 排水重放
        // 本方法后半段。刻意放在 markDispatching 之后：回滚即回到 pending，用户可重试，
        // 不会留下「已决定但无人执行」的行。上方 respond→markDecided→returnRun 的顺序不动。
        if (!dispatchQueueService.claimApproval(approval.getSessionId(), approval.getRunId())) {
            dispatchQueueService.parkApproval(approval, decision, userId);
            logger.info("[LIFECYCLE] service=cp event=chat_approval_queued requestId={} runId={} "
                    + "sessionId={}", requestId, approval.getRunId(), approval.getSessionId());
            Map<String, Object> queued = decisionResponse(requestId, "queued", approved,
                    decision.kind().wireName(), 0, null, modeAtGrant);
            return queued;
        }
        try {
            if (plan != null) {
                // task-161：claim 阶段已把三者写进 approval 行（setModeAtGrant/setPolicyRevision/
                // setSandboxGeneration），重放路径因此从行上读，不再依赖 decide 的局部变量。
                grantWriter.commit(plan, approval.getSessionId(), userId, workspaceId,
                        new ApprovalGrantWriter.GrantContext(approval.getTool(), approval.getArgumentsHash(),
                                modeAtGrant, approval.getPolicyRevision(), approval.getSandboxGeneration()));
            }
        } catch (CpApiException e) {
            // 领域错误（如 workspace OWNER 校验 403）不是写入故障：行标记 dispatch_unknown 可重试，
            // 但客户端必须看到原始状态码而不是被包装成 500。
            approvalRepository.markDispatchUnknown(approval.getRequestId(), e.getCode(), Instant.now());
            appendApprovalHistoryQuietly(approval, ApprovalHistory.EVENT_DISPATCH_UNKNOWN,
                    "dispatching", "dispatch_unknown", null, null, "system", e.getCode());
            logger.error("[LIFECYCLE] service=cp event=approval_rule_write_denied requestId={} code={}",
                    requestId, e.getCode(), e);
            throw e;
        } catch (RuntimeException e) {
            int unknown = approvalRepository.markDispatchUnknown(approval.getRequestId(),
                    "POLICY_RULE_WRITE_FAILED", Instant.now());
            appendApprovalHistoryQuietly(approval, ApprovalHistory.EVENT_DISPATCH_UNKNOWN,
                    "dispatching", "dispatch_unknown", null, null, "system", "POLICY_RULE_WRITE_FAILED");
            logger.error("[LIFECYCLE] service=cp event=approval_rule_write_failed requestId={} marked={}",
                    requestId, unknown, e);
            throw new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR, "POLICY_RULE_WRITE_FAILED",
                    "Approval grant could not be materialized as a policy rule", e);
        }
        long decideStartedNanos = System.nanoTime();
        int decided = approvalRepository.markDecided(approval.getRequestId(),
                approved ? "approved" : "rejected", decision.kind().wireName(), Instant.now());
        if (decided == 0) {
            logger.error("[LIFECYCLE] service=cp event=chat_approval_decide_transition_lost requestId={} expected dispatching state", requestId);
        }
        long decidedNanos = System.nanoTime();
        logger.info("[LIFECYCLE] service=cp event=approval_decide_marked requestId={} origin={} "
                        + "decision={} marked={} markDecidedMs={}",
                requestId, approval.getOrigin(), decision.kind().wireName(), decided,
                (decidedNanos - decideStartedNanos) / 1_000_000L);
        // task-1913: keep the managed entity coherent with the bulk transition. Without this
        // write-back the entity still carries state='pending' (from the caller's read) and the
        // flush after markDecided restores the old state, so a later read sees pending while
        // history says approved. The bulk update is the durable truth; mirror it on the entity.
        approval.setState(approved ? "approved" : "rejected");
        approval.setApproved(approved);
        approval.setDecisionKind(decision.kind().wireName());
        approval.setDecidedAt(Instant.now());
        markGateDeduped(approval.getRequestId().toString());
        // Approval history is now owned by the Approval domain.
        appendApprovalHistory(approval, ApprovalHistory.EVENT_DECIDED, "dispatching",
                approved ? "approved" : "rejected", approved, decision.kind().wireName(), "user", null);
        returnRunFromAwaitingApproval(approval.getRunId());
        audit.record(approval.getSessionId(), approval.getTool(), "approval_decision",
                decision.kind().wireName() + (decision.feedback() == null ? "" : " feedback=" + safeFeedback(decision.feedback())));
        broadcastResolved(approval, requestId, userId, decision, approved);
        // task-2185: the Agent relay is fire-and-forget *after* the durable decision. A slow or
        // failing Agent can no longer hold the user's POST open or roll the row back.
        scheduleAgentRespond(approval, approved, decision.kind().wireName(), decision.feedback(), 1);
        int propagated = propagate(approval, decision);
        return decisionResponse(requestId, "accepted", approved, decision.kind().wireName(), propagated,
                plan, modeAtGrant);
    }

    /**
     * task-2185: bounded, off-thread decision relay. The whole attempt sequence runs on one
     * worker so a retry cannot outlive the executor shutdown; backoff is bounded by attempts.
     */
    private void scheduleAgentRespond(ChatApproval approval, boolean approved, String kind,
                                      String feedback, int attempt) {
        String requestId = approval.getRequestId().toString();
        Runnable relay = () -> runRelay(requestId, approval, approved, kind, feedback, attempt);
        // The Agent's grant retry may reach CP immediately; the decided row must be committed
        // first or consumeApprovedGrant reads the stale dispatching row and refuses the retry.
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    relay.run();
                }
            });
        } else {
            relay.run();
        }
    }

    private void runRelay(String requestId, ChatApproval approval, boolean approved, String kind,
                          String feedback, int attempt) {
        try {
            respondExecutor.execute(() -> relayDecision(requestId, approval, approved, kind, feedback, attempt));
        } catch (RuntimeException rejected) {
            // Decision is already durable; a saturated executor only loses the push vector.
            logger.error("[LIFECYCLE] service=cp event=approval_respond_not_scheduled requestId={} "
                            + "failureType={} decisionDurable=true",
                    requestId, rejected.getClass().getSimpleName());
            audit.record(approval.getSessionId(), approval.getTool(), "approval_respond_failed",
                    "code=EXECUTOR_REJECTED attempts=0");
        }
    }

    void relayDecision(String requestId, ChatApproval approval, boolean approved, String kind,
                       String feedback, int attempt) {
        int current = attempt;
        while (current <= RESPOND_MAX_ATTEMPTS) {
            long started = System.nanoTime();
            try {
                agentClient.respond(requestId, approved, kind, feedback);
                logger.info("[LIFECYCLE] service=cp event=approval_respond_done requestId={} attempt={} elapsedMs={}",
                        requestId, current, (System.nanoTime() - started) / 1_000_000L);
                return;
            } catch (RuntimeException e) {
                String code = e instanceof CpApiException cp ? cp.getCode() : "AGENT_UNAVAILABLE";
                if (current == RESPOND_MAX_ATTEMPTS) {
                    recordRelayFailure(requestId, approval, code, current);
                    return;
                }
                if (!retryableRelayCode(code)) {
                    logger.info("[LIFECYCLE] service=cp event=approval_respond_terminal requestId={} "
                                    + "attempt={} code={} decisionDurable=true",
                            requestId, current, code);
                    return;
                }
                long delay = RESPOND_BACKOFF_BASE_MILLIS * (1L << (current - 1));
                logger.warn("[LIFECYCLE] service=cp event=approval_respond_retry requestId={} attempt={} "
                                + "code={} retryInMs={}",
                        requestId, current, code, delay);
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    recordRelayFailure(requestId, approval, code, current);
                    return;
                }
                current++;
            }
        }
    }

    /**
     * task-2185: a failed relay must not move the durable decision. The audit row is the
     * retryable breadcrumb: state stays approved/rejected and the failure carries the code.
     */
    private void recordRelayFailure(String requestId, ChatApproval approval, String code, int attempts) {
        logger.error("[LIFECYCLE] service=cp event=approval_respond_failed requestId={} origin={} code={} "
                        + "attempts={} decisionDurable=true",
                requestId, approval.getOrigin(), code, attempts);
        audit.record(approval.getSessionId(), approval.getTool(), "approval_respond_failed",
                "code=" + code + " attempts=" + attempts);
    }

    /** Only a transport-class failure is worth retrying; the Agent's own verdicts are terminal. */
    private static boolean retryableRelayCode(String code) {
        return "AGENT_UNAVAILABLE".equals(code) || "AGENT_APPROVAL_FAILED".equals(code);
    }

    /**
     * task-2185 dedupe fingerprint. The canonical body hash already folds ordering and map keys;
     * on top of it we remove volatile request ids (`id`, `requestId`, ids inside params) and fold
     * the model's common `cwd` retry (null ↔ ".") so a semantically identical retry matches.
     */
    private String gateDedupeKey(String runId, String tool, String mcpBody) {
        String argumentsHash = canonicalInvocationHash(tool, mcpBody);
        String fingerprint = argumentsHash;
        try {
            JsonNode root = objectMapper.readTree(mcpBody);
            JsonNode arguments = root.path("params").path("arguments");
            if (!arguments.isMissingNode()) {
                JsonNode normalized = normalizeCwd(arguments.deepCopy());
                Map<String, Object> invocation = new LinkedHashMap<>();
                invocation.put("tool", tool);
                invocation.put("arguments", objectMapper.convertValue(normalized, Object.class));
                fingerprint = "sha256:" + hexSha256(canonicalMapper.writeValueAsString(invocation));
            }
        } catch (Exception ignored) {
            // canonicalInvocationHash already logged; fall back to its value (fail closed).
        }
        return runId + "|" + tool + "|" + fingerprint;
    }

    /** Model retries often flip an absent `cwd` between null and "."; fold both to ".". */
    private static JsonNode normalizeCwd(JsonNode arguments) {
        if (!arguments.isObject()) {
            return arguments;
        }
        JsonNode cwd = arguments.get("cwd");
        if (cwd == null || cwd.isNull() || (cwd.isTextual() && cwd.asText().isBlank())
                || (cwd.isTextual() && ".".equals(cwd.asText().trim()))) {
            ((ObjectNode) arguments).put("cwd", ".");
        }
        return arguments;
    }

    private void rememberGate(String key, String requestId, Instant now) {
        pruneGateDedupe(now);
        gateDedupe.put(key, new GateDedupeEntry(requestId, now.toEpochMilli(), 0L));
    }

    /** Remembered row for this key, still inside the window (live or already decided). */
    private Optional<GateDedupeEntry> recentGate(String key) {
        GateDedupeEntry entry = gateDedupe.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        long reference = entry.decidedAtMillis() > 0 ? entry.decidedAtMillis() : entry.createdAtMillis();
        if (Instant.now().toEpochMilli() - reference > GATE_DEDUPE_WINDOW_SECONDS * 1000L) {
            gateDedupe.remove(key, entry);
            return Optional.empty();
        }
        return Optional.of(entry);
    }

    private void markGateDeduped(String requestId) {
        long now = Instant.now().toEpochMilli();
        gateDedupe.replaceAll((key, entry) ->
                entry.requestId().equals(requestId) ? entry.decided(now) : entry);
    }

    private Optional<GateDedupeEntry> recentlyDecidedGate(String key) {
        GateDedupeEntry entry = gateDedupe.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        long reference = entry.decidedAtMillis() > 0 ? entry.decidedAtMillis() : entry.createdAtMillis();
        long ageMillis = Instant.now().toEpochMilli() - reference;
        if (ageMillis > GATE_DEDUPE_WINDOW_SECONDS * 1000L) {
            gateDedupe.remove(key, entry);
            return Optional.empty();
        }
        return entry.decidedAtMillis() > 0 ? Optional.of(entry) : Optional.empty();
    }

    private void pruneGateDedupe(Instant now) {
        if (gateDedupe.size() < GATE_DEDUPE_MAX_ENTRIES) {
            return;
        }
        long cutoff = now.toEpochMilli() - GATE_DEDUPE_WINDOW_SECONDS * 1000L;
        gateDedupe.values().removeIf(entry -> entry.createdAtMillis() < cutoff);
    }

    /**
     * PLAN-0676 T3（BL-333）：把"这张审批已被决定"广播给会话的所有连接。
     *
     * <p>为什么需要：审批请求本身是会话级广播（`ChatController` 的 `sseManager.send(sessionId,
     * "approval_request", …)`），所以同一会话的每个标签页/浏览器都握着同一张待办卡。此前决定后
     * **没有任何事件**通知其它页——B 页的卡片仍可点：同 kind 再点会拿到幂等的 200 `accepted`
     * （看起来成功、实际什么都没发生），异 kind 拿到 409 `APPROVAL_DECISION_CONFLICT`。两种都不是
     * 用户能理解的"这张卡已经被处理了"。</p>
     *
     * <p><b>只发事件，不改状态机</b>：决定已在前面落库；本方法只做 best-effort 广播，失败只记
     * WARN（与 `approval_gate_relay_skipped` 同风格），绝不影响决定本身的结果。</p>
     *
     * <p>载荷刻意只带"谁、什么决定、什么时候"：不带工具参数、不带反馈正文（反馈可能含敏感上下文，
     * 需要看的人自己拉 `GET /approvals/{id}`）。`decidedBy` 只给 userId，不给 email/name。</p>
     */
    private void broadcastResolved(ChatApproval approval, String requestId, String userId,
                                   ApprovalDecision decision, boolean approved) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("approvalId", requestId);
            payload.put("approved", approved);
            payload.put("decision", decision.kind().wireName());
            payload.put("decidedBy", userId);
            payload.put("decidedAt", Instant.now().toString());
            boolean delivered = sseManager.send(
                    approval.getSessionId(), EventKeys.APPROVAL_DECIDED.key(), payload);
            if (!delivered) {
                // 没有活跃订阅是正常情况（用户可能已关页），不升级成错误。
                logger.debug("[LIFECYCLE] service=cp event=approval_delivery_failed requestId={}",
                        requestId);
            }
        } catch (RuntimeException e) {
            logger.warn("[LIFECYCLE] service=cp event=approval_broadcast_failed requestId={} code={}",
                    requestId, e.getClass().getSimpleName());
        }
    }

    private void returnRunFromAwaitingApproval(String runId) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        int updated = chatRunRepository.transition(UUID.fromString(runId),
                List.of("awaiting_approval"), "running", null, null, null, 0, 0);
        logger.info("[LIFECYCLE] service=cp event=chat_approval_run_returned runId={} updated={}",
                runId, updated);
    }

    /**
     * Terminal rows are idempotent only for the exact recorded decision kind (V16). Legacy rows
     * without a recorded kind keep the boolean comparison; anything else fails closed with 409.
     */
    private Map<String, Object> idempotentTerminal(ChatApproval approval, ApprovalDecision decision,
                                                   boolean approved) {
        String requestId = approval.getRequestId().toString();
        String recordedKind = approval.getDecisionKind();
        if (recordedKind != null) {
            if (!recordedKind.equals(decision.kind().wireName())) {
                throw new CpApiException(HttpStatus.CONFLICT, "APPROVAL_DECISION_CONFLICT",
                        "Approval request already decided with a different decision kind");
            }
            return decisionResponse(requestId, "accepted", approved, recordedKind, 0, null,
                    approval.getModeAtGrant());
        }
        if (approval.getApproved() != null && approval.getApproved() == approved) {
            return decisionResponse(requestId, "accepted", approved, decision.kind().wireName(), 0, null,
                    approval.getModeAtGrant());
        }
        throw new CpApiException(HttpStatus.CONFLICT, "APPROVAL_DECISION_CONFLICT",
                "Approval request already has a different decision");
    }

    /**
     * Session propagation (decision #23): an allow that materialized a rule re-solves the other
     * pending requests of the session and releases the ones the new ruleset now allows; a reject
     * fails the remaining pending requests of the session (同会话连坐). Best-effort per row with
     * explicit logging — the primary decision above already succeeded.
     */
    private int propagate(ChatApproval decided, ApprovalDecision decision) {
        boolean approved = decision.kind().isApproved();
        if (approved && !decision.kind().grantsRule()) {
            // `once` grants one invocation only: it must not release anything else.
            return 0;
        }
        List<ChatApproval> pending = approvalRepository
                .findBySessionIdAndUserIdAndWorkspaceIdAndStateInOrderByCreatedAtAsc(
                        decided.getSessionId(), decided.getUserId(), decided.getWorkspaceId(), List.of("pending"));
        // One context load for the whole sweep instead of one per pending row (V16 review fix).
        PolicyContext context = approved
                ? grantWriter.loadContext(decided.getUserId(), decided.getWorkspaceId(), decided.getSessionId())
                : null;
        int affected = 0;
        int attempted = 0;
        int skipped = 0;
        for (ChatApproval row : pending) {
            if (row.getExpiresAt().isBefore(Instant.now())) {
                continue;
            }
            if (approved && !grantWriter.wouldAllow(row.getTool(), context, row.getSessionId())) {
                continue;
            }
            if (attempted >= MAX_PROPAGATION_PER_DECISION) {
                skipped++;
                continue;
            }
            attempted++;
            if (dispatchPropagated(row, approved)) {
                affected++;
            }
        }
        if (skipped > 0) {
            logger.warn("[LIFECYCLE] service=cp event=approval_propagation_capped sessionId={} skipped={} limit={}",
                    decided.getSessionId(), skipped, MAX_PROPAGATION_PER_DECISION);
        }
        return affected;
    }

    private boolean dispatchPropagated(ChatApproval row, boolean approved) {
        String requestId = row.getRequestId().toString();
        String kind = approved ? "propagated_allow" : "propagated_reject";
        String modeAtGrant = effectiveModeAtGrant(row);
        // A propagated release is still a one-shot grant: it must be consumable exactly once.
        int claimed = approvalRepository.markDispatching(
                row.getRequestId(), approved, modeAtGrant, approved ? "once" : null,
                policyRevision.current(), currentSandboxGeneration(row.getWorkspaceId()), Instant.now());
        if (claimed == 0) {
            return false;
        }
        row.setModeAtGrant(modeAtGrant);
        appendApprovalHistoryQuietly(row, ApprovalHistory.EVENT_DISPATCHING,
                row.getState(), "dispatching", null, null, "user", null);
        approvalRepository.markDecided(row.getRequestId(), approved ? "approved" : "rejected", kind, Instant.now());
        row.setState(approved ? "approved" : "rejected");
        row.setApproved(approved);
        row.setDecisionKind(kind);
        row.setDecidedAt(Instant.now());
        markGateDeduped(requestId);
        // Approval history is now owned by the Approval domain.
        appendApprovalHistory(row, ApprovalHistory.EVENT_DECIDED, "dispatching",
                approved ? "approved" : "rejected", approved, kind, "user", null);
        scheduleAgentRespond(row, approved, kind, null, 1);
        audit.record(row.getSessionId(), row.getTool(),
                approved ? "approval_propagated_allow" : "approval_propagated_reject", requestId);
        logger.info("[LIFECYCLE] service=cp event=approval_propagated requestId={} approved={} sessionId={}",
                requestId, approved, row.getSessionId());
        return true;
    }

    /** Cross-session indicator: counts live actionable approval/retry states only. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> pendingSummaries(String userId, String workspaceId) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Instant> oldest = new LinkedHashMap<>();
        Instant now = Instant.now();
        for (ChatApproval row
                : approvalRepository.findByUserIdAndWorkspaceIdAndStateInAndExpiresAtAfterOrderByCreatedAtAsc(
                        userId, workspaceId, ACTIONABLE_SUMMARY_STATES, now)) {
            if (row.getExpiresAt().isBefore(now)) {
                continue;
            }
            counts.merge(row.getSessionId(), 1, Integer::sum);
            oldest.merge(row.getSessionId(), row.getCreatedAt(),
                    (left, right) -> left.isBefore(right) ? left : right);
        }
        List<Map<String, Object>> summaries = new java.util.ArrayList<>();
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("sessionId", entry.getKey());
            summary.put("workspaceId", workspaceId);
            summary.put("count", entry.getValue());
            summary.put("oldestRequestedAt", oldest.get(entry.getKey()));
            summaries.add(summary);
        }
        return summaries;
    }

    // ---------------------------------------------------------------------------------------
    // G3-a C4-approval (task-188 D-1834): Agent resume claim read mouth (internal service surface)
    // ---------------------------------------------------------------------------------------

    /**
     * The full state vocabulary this mouth reads. Terminal rows (approved/rejected/expired) are
     * durable facts the restarted Agent claims; the three live states fold into the wire
     * {@code pending} (see {@link #agentWaitingRow}).
     */
    private static final List<String> AGENT_WAITING_MOUTH_STATES =
            List.of("pending", "dispatching", "dispatch_unknown", "approved", "rejected", "expired");

    /**
     * G3-a C4-approval (task-188 D-1834): the run's current approval fact as an envelope for the
     * Agent's resume claim (agent-1 {@code _approval_resume_lookup}). Frozen wire shape (agent-1):
     * requestId / state: pending|approved|rejected|expired / feedback? / expiresAt? -- with
     * omitted-never-null keys, same discipline as the user-question mouth.
     *
     * <p>This is a read of the waiting fact, NOT a consume -- the C5/D-1820 deliberate
     * asymmetry: reading an {@code approved} or {@code rejected} row changes NOTHING on the row
     * (no {@code grant_consumed_at}, no markConsumed; the durable consume belongs to the C5
     * dispatch path only). The only write this method may perform is the lazy expiry settlement
     * of an overdue {@code pending} row -- same CAS-predicate discipline as the user-question
     * mouth, landing in the DB -- which is why the transaction is NOT readOnly.</p>
     *
     * <p>State mapping (the wire union has no dispatch states):
     * {@code pending} reads as pending (with expiresAt); {@code dispatching} and
     * {@code dispatch_unknown} fold into pending (a decision is in flight or its result unknown;
     * the C5 explicit retry is a separate mechanism this mouth does not drive);
     * {@code approved}/{@code rejected} surface verbatim with no expiresAt (the deadline is moot
     * once decided); {@code expired} surfaces verbatim with expiresAt (the lapsed deadline is
     * the fact). {@code feedback} is never emitted: decision feedback is fire-and-forget on the
     * respond path and is not durably stored on the row, so the key stays omitted rather than
     * fabricated (省略键不填空值).</p>
     *
     * @param runId run id (path variable; anything non-UUID reads as "no fact")
     * @return the newest waiting-mouth row of the run, mapped; empty when there is none
     */
    @Transactional
    public Optional<AgentApprovalWaitingView> agentWaitingRow(String runId) {
        UUID id;
        try {
            id = UUID.fromString(runId);
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
        Optional<ChatApproval> found = approvalRepository
                .findFirstByRunIdAndStateInOrderByCreatedAtDescRequestIdDesc(
                        id.toString(), AGENT_WAITING_MOUTH_STATES);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        ChatApproval row = found.get();
        Instant now = Instant.now();
        if ("pending".equals(row.getState()) && !row.getExpiresAt().isAfter(now)) {
            int settled = approvalRepository.settleExpiredPendingById(row.getRequestId(), now);
            if (settled != 1) {
                // Lost the CAS race (concurrent decide/dispatch moved the row): report the fresh
                // fact instead of a stale settlement.
                Optional<ChatApproval> fresh = approvalRepository
                        .findFirstByRunIdAndStateInOrderByCreatedAtDescRequestIdDesc(
                                id.toString(), AGENT_WAITING_MOUTH_STATES);
                if (fresh.isEmpty()) {
                    return Optional.empty();
                }
                row = fresh.get();
            } else {
                return Optional.of(new AgentApprovalWaitingView(row.getRequestId().toString(),
                        "expired", row.getExpiresAt()));
            }
        }
        String wireState = switch (row.getState()) {
            case "pending", "dispatching", "dispatch_unknown" -> "pending";
            default -> row.getState();
        };
        Instant expiresAt = "pending".equals(wireState) || "expired".equals(wireState)
                ? row.getExpiresAt() : null;
        return Optional.of(new AgentApprovalWaitingView(row.getRequestId().toString(),
                wireState, expiresAt));
    }

    /**
     * G3-a C4-approval envelope: {@code expiresAt} is carried only while the deadline is a live
     * fact (pending / expired states); {@code feedback} has no durable source and is therefore
     * never part of this view.
     */
    public record AgentApprovalWaitingView(String requestId, String state, Instant expiresAt) {
    }

    /** Feedback is user-authored text: keep it bounded and redacted in the audit trail. */
    private static String safeFeedback(String feedback) {
        String redacted = LogRedactor.redact(feedback);
        return redacted.length() <= 200 ? redacted : redacted.substring(0, 200) + "…";
    }

    /**
     * PLAN-0464 T1.5: the single write path of {@code approval_history}. Runs in
     * the caller's transaction so a history row commits with the
     * {@code approval_requests} transition it describes.
     */
    private void appendApprovalHistory(ChatApproval row, String eventType, String fromState,
                                       String toState, Boolean approved, String decisionKind,
                                       String actorType, String payload) {
        historyWriter.append(row.getRequestId(),
                parseQuietUuid(row.getRunId()),
                parseQuietUuid(row.getSessionId()),
                eventType, fromState, toState, approved, decisionKind, actorType, payload);
    }

    /**
     * Same write, but a history failure must never change an already-committed
     * {@code approval_requests} transition control flow (see decide()).
     */
    private void appendApprovalHistoryQuietly(ChatApproval row, String eventType, String fromState,
                                              String toState, Boolean approved, String decisionKind,
                                              String actorType, String payload) {
        try {
            appendApprovalHistory(row, eventType, fromState, toState, approved, decisionKind,
                    actorType, payload);
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=approval_history_write_failed requestId={} eventType={} failureType={}",
                    row.getRequestId(), eventType, e.getClass().getName(), e);
        }
    }

    private static UUID parseQuietUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String approvalActor(ChatApproval row) {
        if (ChatApproval.ORIGIN_AGENT_RELAY.equals(row.getOrigin())) {
            return "agent";
        }
        return ChatApproval.ORIGIN_CP_GATE.equals(row.getOrigin()) ? "cp" : "system";
    }

    private String safeHistoryPreview(Map<?, ?> payload) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            return json.length() <= PreviewLimits.APPROVAL_HISTORY_PREVIEW_CHARS
                    ? json
                    : json.substring(0, PreviewLimits.APPROVAL_HISTORY_PREVIEW_CHARS);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=approval_preview_serialization_failed exceptionType={}",
                    e.getClass().getSimpleName());
            return "null";
        }
    }

    /**
     * Atomically consumes a policy approval for one exact MCP tool invocation.
     * The approval row remains terminally approved; grant_consumed_at records
     * whether this particular downstream dispatch already used it.
     *
     * <p>T1.7 consume checks are all fail-closed: expiry, mode rank (a grant issued under a
     * stricter mode never survives a looser-to-stricter switch), durable policy revision and
     * sandbox generation. Legacy rows without the V20 columns are rejected. The audit record
     * shares the consume success boundary (R7).</p>
     */
    @Transactional
    public boolean consumeApprovedGrant(String requestId, String userId, String workspaceId,
                                        String sessionId, String tool, String mcpBody) {
        UUID requestUuid;
        try {
            requestUuid = UUID.fromString(requestId);
        } catch (IllegalArgumentException e) {
            return false;
        }
        ChatApproval approval = approvalRepository.findById(requestUuid)
                .filter(row -> userId.equals(row.getUserId())
                        && workspaceId.equals(row.getWorkspaceId())
                        && sessionId.equals(row.getSessionId())
                        && tool.equals(row.getTool())
                        && "approved".equals(row.getState())
                        && row.getGrantConsumedAt() == null)
                .orElse(null);
        if (approval == null || !matchesInvocation(approval, tool, mcpBody)) {
            return false;
        }
        if (!consumeStillValid(approval, sessionId, workspaceId)) {
            return false;
        }
        int consumed = approvalRepository.consumeApprovedGrant(
                requestUuid, userId, workspaceId, sessionId, tool, Instant.now());
        if (consumed == 1) {
            audit.record(sessionId, tool, "approval_grant_consumed", requestId);
            logger.info("[LIFECYCLE] service=cp event=approval_grant_consumed requestId={} sessionId={} tool={}",
                    requestId, sessionId, tool);
            return true;
        }
        logger.info("[LIFECYCLE] service=cp event=approval_grant_replay_rejected requestId={} sessionId={} tool={}",
                requestId, sessionId, tool);
        return false;
    }

    /** All T1.7 consume-time invalidations; a single failure rejects the grant. */
    private boolean consumeStillValid(ChatApproval approval, String sessionId, String workspaceId) {
        Instant now = Instant.now();
        if (approval.getExpiresAt() == null || !approval.getExpiresAt().isAfter(now)) {
            return rejectGrant(approval, "expired");
        }
        Long rowRevision = approval.getPolicyRevision();
        if (rowRevision == null || rowRevision != policyRevision.current()) {
            return rejectGrant(approval, "policy_revision");
        }
        Integer rowGeneration = approval.getSandboxGeneration();
        Integer currentGeneration = currentSandboxGeneration(workspaceId);
        if (rowGeneration == null || currentGeneration == null || !rowGeneration.equals(currentGeneration)) {
            return rejectGrant(approval, "sandbox_generation");
        }
        if (ReusePolicy.modeRank(approval.getModeAtGrant())
                < ReusePolicy.modeRank(currentSessionMode(sessionId))) {
            return rejectGrant(approval, "mode_rank");
        }
        return true;
    }

    private boolean rejectGrant(ChatApproval approval, String reason) {
        logger.info("[LIFECYCLE] service=cp event=approval_grant_rejected requestId={} reason={}",
                approval.getRequestId(), reason);
        return false;
    }

    /**
     * T1.7 session-tier reuse: an exact (sessionId, tool, canonical arguments hash) grant whose
     * mode rank, policy revision and sandbox generation still hold dispatches without a pending
     * approval. A hit is audited ({@code grant_reused scope=session}); every miss stays fail-closed.
     */
    @Transactional(readOnly = true)
    public boolean tryReuseSessionGrant(String sessionId, String workspaceId, String tool, String mcpBody) {
        String argumentsHash = canonicalInvocationHash(tool, mcpBody);
        if (argumentsHash == null) {
            return false;
        }
        SessionPolicyState.Grant grant = sessionPolicyState.grantOf(sessionId, tool, argumentsHash)
                .orElse(null);
        if (grant == null) {
            return false;
        }
        if (grant.policyRevision() != policyRevision.current()) {
            return rejectGrant(grant, "policy_revision");
        }
        Integer currentGeneration = currentSandboxGeneration(workspaceId);
        if (currentGeneration == null || grant.sandboxGeneration() != currentGeneration) {
            return rejectGrant(grant, "sandbox_generation");
        }
        if (ReusePolicy.modeRank(grant.modeAtGrant()) < ReusePolicy.modeRank(currentSessionMode(sessionId))) {
            return rejectGrant(grant, "mode_rank");
        }
        audit.record(sessionId, tool, "grant_reused", "scope=session");
        logger.info("[LIFECYCLE] service=cp event=grant_reused scope=session sessionId={} tool={}",
                sessionId, tool);
        return true;
    }

    private boolean rejectGrant(SessionPolicyState.Grant grant, String reason) {
        logger.info("[LIFECYCLE] service=cp event=grant_reuse_rejected tool={} reason={}", grant.tool(), reason);
        return false;
    }

    /**
     * T1.7 gate-side idempotency: the live non-terminal row for one exact invocation, if any.
     * The gate must reuse this row instead of archiving a duplicate approval request.
     */
    @Transactional(readOnly = true)
    public Optional<ChatApproval> findLivePendingForInvocation(String sessionId, String tool,
                                                               String argumentsHash) {
        String normalized = ReusePolicy.normalizeArgumentsHash(argumentsHash);
        if (sessionId == null || sessionId.isBlank() || tool == null || tool.isBlank() || normalized == null) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        return approvalRepository
                .findBySessionIdAndToolAndArgumentsHashAndStateInOrderByCreatedAtAsc(
                        sessionId, tool, normalized, REPLAYABLE_STATES)
                .stream()
                .filter(row -> row.getExpiresAt() != null && row.getExpiresAt().isAfter(now))
                .findFirst();
    }

    /**
     * Gate-side creation outcome (T1.9): {@link #parked()} marks a live row that is waiting for an
     * external answer (push a card / register the Agent waiter); a non-parked outcome is a
     * terminal answerer rejection — the gate must answer with a normal fail-closed denial instead
     * of an approval signal, because no card/waiter can ever resolve it.
     */
    public record GateApprovalOutcome(ChatApproval row, boolean parked) {

        public static GateApprovalOutcome parked(ChatApproval row) {
            return new GateApprovalOutcome(row, true);
        }

        public static GateApprovalOutcome rejected(ChatApproval row) {
            return new GateApprovalOutcome(row, false);
        }

        public static GateApprovalOutcome deduped(ChatApproval row) {
            // task-2185: never re-park or re-card a already-decided ask. The gate answers with
            // a visible refusal; a legitimate retry instead carries the grant header and is
            // consumed by consumeApprovedGrant before this path is ever reached.
            return new GateApprovalOutcome(row, false);
        }
    }

    /** True when the row is live and waiting for an answer (never for a terminal answerer reject). */
    public boolean isAwaitingAnswer(ChatApproval approval) {
        return approval != null && REPLAYABLE_STATES.contains(approval.getState());
    }

    /**
     * Post-gate approval creation (T1.7/T1.9): reuse the live row for the same exact invocation or
     * persist a new pending request owned by the authenticated run. The canonical hash and the
     * bounded redacted preview are derived from the same MCP body the gate evaluated. The run is
     * moved to {@code awaiting_approval} exactly like the Agent-relay path. Empty means the caller
     * must fall back to the legacy fail-closed 409 (missing or foreign run context).
     */
    @Transactional
    public Optional<GateApprovalOutcome> recordGatePending(String sessionId, String runId, String userId,
                                                           String workspaceId, String tool, String mcpBody,
                                                           Instant expiresAt) {
        if (runId == null || runId.isBlank() || sessionId == null || sessionId.isBlank()
                || tool == null || tool.isBlank() || mcpBody == null || mcpBody.isBlank()
                || expiresAt == null) {
            return Optional.empty();
        }
        String canonicalBody = canonicalApprovalBody(tool, mcpBody);
        String argumentsHash = canonicalInvocationHash(tool, canonicalBody);
        String dedupeKey = gateDedupeKey(runId, tool, canonicalBody);
        // task-2185: a parallel duplicate delivery (same run+tool+normalized arguments in the
        // window) reuses the remembered row so two tabs/retries never raise two cards.
        Optional<GateDedupeEntry> remembered = recentGate(dedupeKey);
        if (remembered.isPresent()) {
            ChatApproval live = approvalRepository.findById(UUID.fromString(remembered.get().requestId()))
                    .filter(candidate -> userId.equals(candidate.getUserId())
                            && workspaceId.equals(candidate.getWorkspaceId()))
                    .orElse(null);
            if (live != null && isAwaitingAnswer(live)) {
                // Same run key: the first ask already parked this run; re-parking is a no-op.
                logger.info("[LIFECYCLE] service=cp event=gate_approval_duplicate_suppressed requestId={} "
                                + "runId={} tool={} state={} windowS={}",
                        live.getRequestId(), runId, tool, live.getState(), GATE_DEDUPE_WINDOW_SECONDS);
                return Optional.of(GateApprovalOutcome.parked(live));
            }
        }
        Optional<ChatApproval> existing = findLivePendingForInvocation(sessionId, tool, argumentsHash);
        boolean reused = existing.isPresent();
        if (!reused) {
            // task-2185: a just-approved identical ask is a retry, not a new user decision.
            // The user decided this exact run+tool+arguments moments ago; re-parking the run
            // and opening a second card is the "approve → new modal" loop.
            Optional<GateDedupeEntry> deduped = recentlyDecidedGate(dedupeKey);
            if (deduped.isPresent()) {
                ChatApproval decided = approvalRepository.findById(UUID.fromString(deduped.get().requestId()))
                        .filter(row -> userId.equals(row.getUserId()) && workspaceId.equals(row.getWorkspaceId()))
                        .orElse(null);
                // A consumed one-shot grant is no longer "the same decision": a genuine second
                // invocation must surface as a refusal, never as another pending card.
                if (decided != null && isTerminal(decided.getState())) {
                    logger.info("[LIFECYCLE] service=cp event=gate_approval_deduped requestId={} "
                                    + "runId={} tool={} state={} windowS={}",
                            decided.getRequestId(), runId, tool, decided.getState(),
                            GATE_DEDUPE_WINDOW_SECONDS);
                    return Optional.of(GateApprovalOutcome.deduped(decided));
                }
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("requestId", UUID.randomUUID().toString());
            payload.put("runId", runId);
            payload.put("sessionId", sessionId);
            payload.put("tool", tool);
            payload.put("action", ToolCatalogMetadata.actionLabel(tool));
            payload.put("details", gateDetailsPreview(tool, canonicalBody));
            payload.put("argumentsHash", argumentsHash);
            payload.put("expiresAt", expiresAt.toString());
            // PLAN-0337 V25: gate-created rows are tagged cp_gate so the durable row (and any
            // audit/statistics query) can tell them apart from Agent-relayed model requests.
            existing = Optional.of(recordPending(payload, sessionId, runId, userId, workspaceId,
                    ChatApproval.ORIGIN_CP_GATE));
            rememberGate(dedupeKey, existing.get().getRequestId().toString(), Instant.now());
        }
        ChatApproval row = existing.get();
        // T1.9: an answerer-rejected row is terminal from creation; parking the run on
        // awaiting_approval would make it wait for an answer that can never come.
        if (isAwaitingAnswer(row)) {
            chatRunRepository.transition(UUID.fromString(runId), List.of("running", "streaming"),
                    "awaiting_approval", null, null, null, 0, 0);
            logger.info("[LIFECYCLE] service=cp event=chat_approval_gate_pending requestId={}"
                            + " sessionId={} runId={} reused={}",
                    row.getRequestId(), sessionId, runId, reused);
            return Optional.of(GateApprovalOutcome.parked(row));
        }
        logger.info("[LIFECYCLE] service=cp event=chat_approval_gate_answerer_rejected requestId={}"
                        + " sessionId={} runId={} state={}",
                row.getRequestId(), sessionId, runId, row.getState());
        return Optional.of(GateApprovalOutcome.rejected(row));
    }

    /** Bounded, redacted preview for a gate-created approval; raw arguments never persist. */
    private String gateDetailsPreview(String tool, String mcpBody) {
        try {
            JsonNode arguments = objectMapper.readTree(mcpBody).path("params").path("arguments");
            Map<String, Object> wrapper = new LinkedHashMap<>();
            wrapper.put("tool", tool);
            wrapper.put("arguments", arguments.isMissingNode()
                    ? Map.of() : objectMapper.convertValue(arguments, Object.class));
            String redacted = LogRedactor.redact(objectMapper.writeValueAsString(wrapper));
            return redacted.length() <= MAX_DETAILS_LENGTH
                    ? redacted : redacted.substring(0, MAX_DETAILS_LENGTH);
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=gate_approval_preview_failed tool={}", tool);
            return "{\"tool\":\"" + tool + "\",\"arguments\":\"[REDACTED]\"}";
        }
    }

    /** Canonical live payload for the SSE approval card (same shape as replay, replayed=false). */
    public Map<String, Object> livePayload(ChatApproval approval) {
        return payloadFor(approval, false);
    }

    /** Safe display-only policy summary of one durable row (used by the gate 409 extension). */
    public Optional<Map<String, Object>> displayPolicy(ChatApproval approval) {
        return policySummary.readStored(approval.getPolicySummary());
    }

    /**
     * Session mode at decision time (PLAN-0337): the persisted session override, else the builtin
     * manual. The workspace default is intentionally not folded in here — a grant stores the mode
     * that was actually in force for the session tier.
     */
    private String currentSessionMode(String sessionId) {
        return sessionApprovalMode.modeOf(sessionId)
                .filter(mode -> mode != null && !mode.isBlank())
                .orElse(LayeredPolicyResolver.MODE_MANUAL);
    }

    /** Workspace sandbox generation; null when the workspace cannot be read (fail-closed). */
    private Integer currentSandboxGeneration(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            return null;
        }
        try {
            return workspaceRepository.findById(UUID.fromString(workspaceId))
                    .map(Workspace::getGeneration)
                    .map(generation -> generation == null ? 0 : generation)
                    .orElse(null);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Reuse tier recorded on the row; rejected decisions have no reusable scope. */
    private static String reuseScopeOf(ApprovalDecision decision) {
        return decision.kind().isApproved() ? decision.kind().wireName() : null;
    }

    // PLAN-292 M1 (H1): match by canonical arguments hash first so a truncated
    // preview cannot fail an approved large write (409 after approval). Rows
    // without a stored hash (pre-V9) keep the legacy whole-JSON comparison.
    // Every miss stays fail-closed: the caller maps false to 409/404 upstream.
    private boolean matchesInvocation(ChatApproval approval, String tool, String mcpBody) {
        String storedHash = approval.getArgumentsHash();
        if (storedHash != null && !storedHash.isBlank()) {
            return matchesArgumentsHash(storedHash, tool, mcpBody);
        }
        return matchesMcpInvocation(approval.getDetails(), tool, mcpBody);
    }

    // Canonical form is the Agent's approval details payload:
    // {"tool": <tool>, "arguments": <mcp params.arguments>} serialized with
    // sorted keys, compact separators and raw UTF-8 (Python json.dumps
    // ensure_ascii=False, sort_keys=True, separators=(",", ":")).
    private boolean matchesArgumentsHash(String storedHash, String tool, String mcpBody) {
        String computed = canonicalInvocationHash(tool, mcpBody);
        if (computed == null || !computed.equals(ReusePolicy.normalizeArgumentsHash(storedHash))) {
            logger.info("[LIFECYCLE] service=cp event=approval_grant_hash_mismatch tool={}", tool);
            return false;
        }
        return true;
    }

    /** Canonical invocation hash ({@code sha256:...}) or null when the body cannot be matched. */
    private String canonicalInvocationHash(String tool, String mcpBody) {
        if (tool == null || tool.isBlank() || mcpBody == null || mcpBody.isBlank()) {
            return null;
        }
        try {
            JsonNode arguments = objectMapper.readTree(canonicalInvocationBody(tool, mcpBody))
                    .path("params").path("arguments");
            if (arguments.isMissingNode()) {
                logger.warn("[LIFECYCLE] service=cp event=approval_grant_hash_mismatch tool={} reason=missing_arguments", tool);
                return null;
            }
            Map<String, Object> invocation = new LinkedHashMap<>();
            invocation.put("tool", tool);
            invocation.put("arguments", objectMapper.convertValue(arguments, Object.class));
            return "sha256:" + hexSha256(canonicalMapper.writeValueAsString(invocation));
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=approval_grant_payload_invalid tool={} reason={}",
                    tool, e.getMessage());
            return null;
        }
    }

    /**
     * {@code spawn_agent} has one canonical arguments form: the durable Agent preview may be
     * prompt-only while a later request spells out its defaults (or arrives as a full JSON-RPC
     * body). Normalizing on both the gate-write and consume paths keeps semantic equality
     * survivable, while a changed prompt/target/mode/refs/snapshot still hashes differently.
     * Every other tool keeps its existing {@code params.arguments} hash semantics.
     */
    private String canonicalInvocationBody(String tool, String mcpBody)
            throws tools.jackson.core.JacksonException {
        if (!ChatSubmissionService.SPAWN_TOOL_NAME.equals(tool)) {
            return mcpBody;
        }
        return SpawnAgents.canonicalApprovalBody(mcpBody, objectMapper, logger);
    }

    /** Freeze shape before the hash/preview are derived; an unreadable body keeps legacy behavior. */
    private String canonicalApprovalBody(String tool, String mcpBody) {
        try {
            return canonicalInvocationBody(tool, mcpBody);
        } catch (Exception invalid) {
            return mcpBody;
        }
    }

    private static String hexSha256(String canonical) {
        try {
            byte[] digest = MessageDigest.getInstance(HASH_ALGORITHM)
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 message digest unavailable", e);
        }
    }

    private boolean matchesMcpInvocation(String details, String tool, String mcpBody) {
        try {
            JsonNode approved = objectMapper.readTree(details);
            JsonNode current = objectMapper.readTree(mcpBody);
            return tool.equals(approved.path("tool").asText())
                    && approved.path("arguments").equals(current.path("params").path("arguments"));
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=approval_grant_payload_invalid tool={} reason={}",
                    tool, e.getMessage());
            return false;
        }
    }

    Map<String, Object> payloadFor(ChatApproval approval, boolean replayed) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", approval.getRequestId().toString());
        payload.put("runId", approval.getRunId());
        payload.put("sessionId", approval.getSessionId());
        payload.put("workspaceId", approval.getWorkspaceId());
        // task-2283: the applicant is the human whose Run parked the Ask. The principal id is the
        // durable link; displayName is a read-side projection and may be null for a deleted user.
        Map<String, Object> applicant = new LinkedHashMap<>();
        applicant.put("principalId", approval.getUserId());
        applicant.put("displayName", applicantDisplayName(approval.getUserId()));
        payload.put("applicant", applicant);
        payload.put("tool", approval.getTool());
        payload.put("action", approval.getAction());
        payload.put("details", approval.getDetails());
        payload.put("argumentsHash", approval.getArgumentsHash());
        payload.put("expiresAt", approval.getExpiresAt());
        payload.put("state", approval.getState());
        // PLAN-0371 (APV-4): expose the durable creation provenance to the read side.
        // `cp_gate` = CP policy gate, `agent_relay` = model-initiated request_approval;
        // legacy rows predating V25 keep null and the UI must stay quiet.
        payload.put("origin", approval.getOrigin());
        payload.put("replayed", replayed);
        policySummary.readStored(approval.getPolicySummary()).ifPresent(policy -> {
            if (approval.getModeAtGrant() != null && !approval.getModeAtGrant().isBlank()) {
                Map<String, Object> enriched = new LinkedHashMap<>(policy);
                enriched.put("modeAtGrant", approval.getModeAtGrant());
                payload.put("policy", enriched);
            } else {
                payload.put("policy", policy);
            }
        });
        if (!payload.containsKey("policy")
                && approval.getModeAtGrant() != null && !approval.getModeAtGrant().isBlank()) {
            payload.put("modeAtGrant", approval.getModeAtGrant());
        }
        return payload;
    }

    /** Mirrors the roster's human display source (`users.username`); null means "unknown" to the UI. */
    private String applicantDisplayName(String userId) {
        if (userRepository == null || userId == null || userId.isBlank()) {
            return null;
        }
        try {
            return userRepository.findById(UUID.fromString(userId))
                    .map(user -> {
                        String username = user.getUsername();
                        return username == null || username.isBlank() ? null : username;
                    })
                    .orElse(null);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String effectiveModeAtGrant(ChatApproval approval) {
        String storedMode = approval.getModeAtGrant();
        if (storedMode != null && !storedMode.isBlank()) {
            return storedMode;
        }
        return currentSessionMode(approval.getSessionId());
    }

    private Map<String, Object> decisionResponse(String requestId, String status, boolean approved,
                                                 String decisionKind, int propagated,
                                                 ApprovalGrantWriter.RulePlan plan,
                                                 String modeAtGrant) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", status);
        response.put("requestId", requestId);
        response.put("approved", approved);
        response.put("decision", decisionKind);
        response.put("propagated", propagated);
        response.put("modeAtGrant", modeAtGrant);
        if (plan != null) {
            Map<String, Object> rule = new LinkedHashMap<>();
            rule.put("layer", plan.layer());
            rule.put("actionClass", plan.actionClass());
            rule.put("resource", plan.resource());
            rule.put("effect", plan.effect().name().toLowerCase());
            response.put("rule", rule);
        }
        return response;
    }

    private boolean isTerminal(String state) {
        return "approved".equals(state) || "rejected".equals(state) || "expired".equals(state);
    }

    /** Malformed ids must surface as 400 INVALID_REQUEST, never a raw 500 (PLAN-290 M0.4). */
    private UUID parseRequestId(String requestId) {
        try {
            return UUID.fromString(requestId);
        } catch (Exception e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "requestId is invalid", e);
        }
    }

    private String required(Map<?, ?> payload, String key) {
        String value = optional(payload, key, "");
        if (value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_INVALID", key + " is required");
        }
        return value;
    }

    private String optional(Map<?, ?> payload, String key, String fallback) {
        Object value = payload.get(key);
        return value == null ? fallback : String.valueOf(value);
    }

    private Instant parseExpiresAt(Object raw) {
        if (raw == null) {
            return Instant.now().plus(5, ChronoUnit.MINUTES);
        }
        try {
            return Instant.parse(String.valueOf(raw));
        } catch (Exception e) {
            throw new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_EVENT_INVALID", "expiresAt is invalid", e);
        }
    }
}
