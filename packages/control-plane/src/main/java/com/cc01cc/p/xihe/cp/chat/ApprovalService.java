package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.chat.entity.ApprovalHistory;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.policy.PolicyRevision;
import com.cc01cc.p.xihe.cp.policy.SessionApprovalMode;
import com.cc01cc.p.xihe.cp.policy.SessionPolicyState;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import tools.jackson.databind.ObjectMapper;

@Service
public class ApprovalService {
    public static final long DEFAULT_GATE_TTL_SECONDS = 300;
    static final List<String> REPLAYABLE_STATES = List.of("pending", "dispatching", "dispatch_unknown");
    private static final Logger logger = LoggerFactory.getLogger(ApprovalService.class);
    private static final int MAX_ACTION_LENGTH = 512;
    private static final int MAX_ARGUMENTS_HASH_LENGTH = 96;
    private static final int MAX_DETAILS_LENGTH = 512;
    private final ChatApprovalRepository approvalRepository;
    private final ChatRunRepository chatRunRepository;
    private final ApprovalHistoryRecorder history;
    private final ApprovalQueryService query;
    private final ApprovalPendingCreation pendingCreation;
    private final ApprovalGateService gate;
    private final ApprovalDecisionService decision;
    private final Executor respondExecutor;
    private final boolean ownsRespondExecutor;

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
        this.respondExecutor = respondExecutor;
        this.ownsRespondExecutor = ownsRespondExecutor;
        this.history = new ApprovalHistoryRecorder(historyWriter, objectMapper);
        this.query = new ApprovalQueryService(approvalRepository, policySummary, userRepository,
                sessionApprovalMode, workspaceRepository);
        this.pendingCreation = new ApprovalPendingCreation(answererChain, pendingStore, this.history,
                triggerEvents, objectMapper, audit, agentClient);
        this.gate = new ApprovalGateService(approvalRepository, chatRunRepository, audit,
                policyRevision, sessionPolicyState, objectMapper, this::recordPending, this.query);
        this.decision = new ApprovalDecisionService(approvalRepository, chatRunRepository,
                agentClient, grantWriter, audit, policyRevision, sseManager, dispatchQueueService,
                identity, respondExecutor, this.query, this.gate, this.history);
    }

    @PreDestroy
    void shutdownRespondExecutor() {
        if (ownsRespondExecutor && respondExecutor instanceof ExecutorService service) {
            service.shutdownNow();
        }
    }

    public record DecidedApprovalView(String tool, String action, String state, Boolean approved) {}

    @Transactional(readOnly = true)
    public List<DecidedApprovalView> listDecidedForConstraints(String sessionId) {
        return query.listDecidedForConstraints(sessionId);
    }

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
            history.append(existing, ApprovalHistory.EVENT_REQUESTED, null, "pending",
                    null, null, history.approvalActor(existing), history.safeHistoryPreview(payload));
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
        return pendingCreation.create(approval, payload, runId, requestId, run);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> replayPending(String sessionId, String userId, String workspaceId) {
        return query.replayPending(sessionId, userId, workspaceId);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> findActiveForRun(String runId, String userId, String workspaceId) {
        return query.findActiveForRun(runId, userId, workspaceId);
    }

    @Transactional
    public int expirePendingForTerminalRun(String runId, String terminalStatus) {
        return decision.expirePendingForTerminalRun(runId, terminalStatus);
    }

    public Map<String, Object> decide(String requestId, String userId, String workspaceId,
                                      ApprovalDecision approvalDecision) {
        return decision.decide(requestId, userId, workspaceId, approvalDecision);
    }

    public Map<String, Object> replayQueuedDecision(String requestId, String userId, String workspaceId,
                                                    ApprovalDecision approvalDecision) {
        return decision.replayQueuedDecision(requestId, userId, workspaceId, approvalDecision);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> pendingSummaries(String userId, String workspaceId) {
        return query.pendingSummaries(userId, workspaceId);
    }

    public record AgentApprovalWaitingView(String requestId, String state, Instant expiresAt) {
    }

    @Transactional
    public Optional<AgentApprovalWaitingView> agentWaitingRow(String runId) {
        return query.agentWaitingRow(runId);
    }

    @Transactional
    public boolean consumeApprovedGrant(String requestId, String userId, String workspaceId,
                                        String sessionId, String tool, String mcpBody) {
        return gate.consumeApprovedGrant(requestId, userId, workspaceId, sessionId, tool, mcpBody);
    }

    @Transactional(readOnly = true)
    public boolean tryReuseSessionGrant(String sessionId, String workspaceId, String tool, String mcpBody) {
        return gate.tryReuseSessionGrant(sessionId, workspaceId, tool, mcpBody);
    }

    @Transactional(readOnly = true)
    public Optional<ChatApproval> findLivePendingForInvocation(String sessionId, String tool,
                                                               String argumentsHash) {
        return gate.findLivePendingForInvocation(sessionId, tool, argumentsHash);
    }

    public record GateApprovalOutcome(ChatApproval row, boolean parked) {
        public static GateApprovalOutcome parked(ChatApproval row) {
            return new GateApprovalOutcome(row, true);
        }

        public static GateApprovalOutcome rejected(ChatApproval row) {
            return new GateApprovalOutcome(row, false);
        }

        public static GateApprovalOutcome deduped(ChatApproval row) {
            return new GateApprovalOutcome(row, false);
        }
    }

    public boolean isAwaitingAnswer(ChatApproval approval) {
        return gate.isAwaitingAnswer(approval);
    }

    @Transactional
    public Optional<GateApprovalOutcome> recordGatePending(String sessionId, String runId, String userId,
                                                           String workspaceId, String tool, String mcpBody,
                                                           Instant expiresAt) {
        return gate.recordGatePending(sessionId, runId, userId, workspaceId, tool, mcpBody, expiresAt);
    }

    Map<String, Object> payloadFor(ChatApproval approval, boolean replayed) {
        return query.payloadFor(approval, replayed);
    }

    public Map<String, Object> livePayload(ChatApproval approval) {
        return query.livePayload(approval);
    }

    public Optional<Map<String, Object>> displayPolicy(ChatApproval approval) {
        return query.displayPolicy(approval);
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
