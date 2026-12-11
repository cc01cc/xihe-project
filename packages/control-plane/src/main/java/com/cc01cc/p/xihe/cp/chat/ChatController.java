package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import com.cc01cc.p.xihe.cp.event.UserChannelPort;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.provider.ApiRequestValidator;
import com.cc01cc.p.xihe.cp.status.HealthMonitor;
import com.cc01cc.p.xihe.cp.status.RequestQueue;
import tools.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Chat HTTP surface. task-1265 split the run lifecycle, SSE relay, approval relay and read
 * projections into {@code chat.run}; this class keeps the endpoint declarations, argument
 * assembly and exception mapping only.
 */
@RestController
public class ChatController implements SpawnJoinDispatcher {

    static final Logger logger = LoggerFactory.getLogger(ChatController.class);

    final HttpClient agentHttpClient;
    final ObjectMapper objectMapper;
    final SseEmitterManager sseManager;
    final ApprovalService approvalService;
    final UserQuestionService userQuestionService;
    final UserChannelPort userChannel;
    final com.cc01cc.p.xihe.cp.context.service.ContextService contextService;
    final ChatSubmissionService chatSubmissionService;
    final FollowUpQueueService followUpQueueService;
    final SessionService sessionService;
    final AgentPrincipalService agentPrincipalService;
    final com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService sessionParticipantService;
    final WakeFanOutService wakeFanOutService;
    final com.cc01cc.p.xihe.cp.chat.service.ParticipantCapabilityService participantCapabilityService;
    final ConcurrentHashMap<String, String> runParticipants = new ConcurrentHashMap<>();
    final ChatAttachmentService chatAttachmentService;
    final HealthMonitor healthMonitor;
    final RequestQueue requestQueue;
    final ChatProviderLeasePort credentialLeases;
    final ApiRequestValidator requestValidator;
    final ChatRunRagContextService ragContextService;
    final com.cc01cc.p.xihe.cp.context.service.MentionPathResolver mentionPathResolver;
    final ConfigService configService;
    /**
     * task-2206: the one derivation point for a Run's tool face. Optional only because unit tests
     * build this controller without Spring; production always has the grant service.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<com.cc01cc.p.xihe.cp.chat.service.SessionGrantService>
            sessionGrantService;
    /**
     * task-2279: spawn-join resume reads the parent Run's latest safe checkpoint. Optional only
     * because unit tests build this controller without Spring.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.cc01cc.p.xihe.cp.checkpoint.AgentGraphCheckpointService agentGraphCheckpoints;
    final com.cc01cc.p.xihe.cp.mcp.McpRelayToolRecorder mcpRelayToolRecorder;
    final com.cc01cc.p.xihe.cp.mcp.McpToolTimeoutService mcpToolTimeoutService;
    final com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy toolTimeoutPolicy;
    final ChatRunCancellationService chatRunCancellationService;
    final ChatRunTerminalService chatRunTerminalService;
    final ChatRunReadService chatRunReadService;
    final ChatRunTransportService chatRunTransportService;
    final SessionMonitorService sessionMonitorService;
    final ChatRunDispatchQueueService dispatchQueueService;
    final ChatRunLifecycleService chatRunLifecycleService;
    final MessageReadService messageReadService;
    final com.cc01cc.p.xihe.cp.context.service.ContextSourceRefreshService contextSourceRefreshService;
    final ContextFingerprintRecorder contextFingerprintRecorder;
    final ProviderRequestFingerprintRecorder providerRequestFingerprintRecorder;
    final com.cc01cc.p.xihe.cp.usage.UsageCostMapper usageCostMapper;
    final com.cc01cc.p.xihe.cp.context.service.ContextTemplateSourceService contextTemplateSourceService;
    final ApplicationEventPublisher eventPublisher;
    final ChatActiveRunRegistry activeRunRegistry;
    final com.cc01cc.p.xihe.cp.policy.ResourceGovernor governor;
    com.cc01cc.p.xihe.cp.observability.CpBusinessMetrics businessMetrics;

    static final String SUPPRESSED_NO_RESPONDER = "suppressed_no_responder";
    static final java.time.Duration LEASE_TTL = java.time.Duration.ofMinutes(10);
    static final String INSTANCE_ID = UUID.randomUUID().toString();
    static final String FOLLOW_UP_QUEUE_RESERVATION_PREFIX = "follow-up-queue:";
    /** Only domains the Agent run actually consumes from the frozen Session snapshot. */
    static final List<String> AGENT_RUN_OVERRIDE_DOMAINS =
            List.of("model-config", "agent-config");

    @Value("${cp.agent-url:http://localhost:12632/chat}")
    String agentUrl;

    @Value("${cp.agent-api-token:}")
    String agentApiToken;

    @org.springframework.beans.factory.annotation.Autowired
    com.cc01cc.p.xihe.cp.auth.AgentRunTokenService agentRunTokens;

    final ChatRunLifecycle lifecycle;
    final ChatFollowUpDispatch followUpDispatch;
    final ChatRunQueries queries;
    final ChatRunExecution execution;
    final SpawnJoinDispatch spawnJoinDispatch;
    final ChatRunStream stream;
    final ChatRunApproval approval;
    final ChatRunSupport support;
    final ChatRunDiagnostics diagnostics;

    public ChatController(
            ObjectMapper objectMapper, SseEmitterManager sseManager, ApprovalService approvalService,
            com.cc01cc.p.xihe.cp.context.service.ContextService contextService,
            ChatSubmissionService chatSubmissionService, FollowUpQueueService followUpQueueService,
            SessionService sessionService, AgentPrincipalService agentPrincipalService,
            com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService sessionParticipantService,
            WakeFanOutService wakeFanOutService,
            com.cc01cc.p.xihe.cp.chat.service.ParticipantCapabilityService participantCapabilityService,
            ChatAttachmentService chatAttachmentService, ChatActiveRunRegistry activeRunRegistry,
            HealthMonitor healthMonitor, RequestQueue requestQueue,
            ChatProviderLeasePort credentialLeases,
            ApiRequestValidator requestValidator, ChatRunRagContextService ragContextService,
            ConfigService configService,
            com.cc01cc.p.xihe.cp.mcp.McpRelayToolRecorder mcpRelayToolRecorder,
            com.cc01cc.p.xihe.cp.mcp.McpToolTimeoutService mcpToolTimeoutService,
            com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy toolTimeoutPolicy,
            ChatRunCancellationService chatRunCancellationService,
            ChatRunTerminalService chatRunTerminalService, ChatRunReadService chatRunReadService,
            ChatRunTransportService chatRunTransportService, SessionMonitorService sessionMonitorService,
            ChatRunLifecycleService chatRunLifecycleService, MessageReadService messageReadService,
            com.cc01cc.p.xihe.cp.context.service.ContextSourceRefreshService contextSourceRefreshService,
            com.cc01cc.p.xihe.cp.usage.UsageCostMapper usageCostMapper,
            com.cc01cc.p.xihe.cp.context.service.ContextTemplateSourceService contextTemplateSourceService,
            ApplicationEventPublisher eventPublisher,
            com.cc01cc.p.xihe.cp.policy.ResourceGovernor governor,
            com.cc01cc.p.xihe.cp.context.service.MentionPathResolver mentionPathResolver,
            ContextFingerprintRecorder contextFingerprintRecorder, UserQuestionService userQuestionService,
            UserChannelPort userChannel,
            ProviderRequestFingerprintRecorder providerRequestFingerprintRecorder,
            ChatRunDispatchQueueService dispatchQueueService) {
        this.agentHttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.objectMapper = objectMapper;
        this.sseManager = sseManager;
        this.approvalService = approvalService;
        this.contextService = contextService;
        this.chatSubmissionService = chatSubmissionService;
        this.followUpQueueService = followUpQueueService;
        this.sessionService = sessionService;
        this.agentPrincipalService = agentPrincipalService;
        this.sessionParticipantService = sessionParticipantService;
        this.wakeFanOutService = wakeFanOutService;
        this.participantCapabilityService = participantCapabilityService;
        this.chatAttachmentService = chatAttachmentService;
        this.activeRunRegistry = activeRunRegistry;
        this.governor = governor;
        this.healthMonitor = healthMonitor;
        this.requestQueue = requestQueue;
        this.credentialLeases = credentialLeases;
        this.requestValidator = requestValidator;
        this.ragContextService = ragContextService;
        this.mentionPathResolver = mentionPathResolver;
        this.contextFingerprintRecorder = contextFingerprintRecorder;
        this.userQuestionService = userQuestionService;
        this.userChannel = userChannel;
        this.providerRequestFingerprintRecorder = providerRequestFingerprintRecorder;
        this.dispatchQueueService = dispatchQueueService;
        this.configService = configService;
        this.mcpRelayToolRecorder = mcpRelayToolRecorder;
        this.mcpToolTimeoutService = mcpToolTimeoutService;
        this.toolTimeoutPolicy = toolTimeoutPolicy;
        this.chatRunCancellationService = chatRunCancellationService;
        this.chatRunTerminalService = chatRunTerminalService;
        this.chatRunReadService = chatRunReadService;
        this.chatRunTransportService = chatRunTransportService;
        this.sessionMonitorService = sessionMonitorService;
        this.chatRunLifecycleService = chatRunLifecycleService;
        this.messageReadService = messageReadService;
        this.contextSourceRefreshService = contextSourceRefreshService;
        this.usageCostMapper = usageCostMapper;
        this.contextTemplateSourceService = contextTemplateSourceService;
        this.eventPublisher = eventPublisher;
        this.lifecycle = new ChatRunLifecycle(this);
        this.followUpDispatch = new ChatFollowUpDispatch(this);
        this.queries = new ChatRunQueries(this);
        this.execution = new ChatRunExecution(this);
        this.spawnJoinDispatch = new SpawnJoinDispatch(this);
        this.stream = new ChatRunStream(this);
        this.approval = new ChatRunApproval(this);
        this.support = new ChatRunSupport(this);
        this.diagnostics = new ChatRunDiagnostics(this);
        healthMonitor.setOnServiceRecovered(serviceName -> {
            if ("agent".equals(serviceName)) {
                lifecycle.drainQueuedRequests();
            }
        });
    }

    /** task-1150: optional CP business metrics; the positional constructor is built by tests. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setBusinessMetrics(com.cc01cc.p.xihe.cp.observability.CpBusinessMetrics metrics) {
        this.businessMetrics = metrics;
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/sessions/{sessionId}/follow-ups")
    public ResponseEntity<FollowUpQueueSnapshot> getFollowUpQueue(@PathVariable String sessionId) {
        return ResponseEntity.ok(followUpQueueService.snapshot(
                sessionId, TenantContext.getUserId(), TenantContext.getWorkspaceId()));
    }

    @PreAuthorize("isAuthenticated()")
    @DeleteMapping("/api/v1/sessions/{sessionId}/follow-ups/{itemId}")
    public ResponseEntity<FollowUpQueueSnapshot> withdrawFollowUp(
            @PathVariable String sessionId, @PathVariable UUID itemId) {
        return queries.withdrawFollowUp(sessionId, itemId);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/sessions/{sessionId}/follow-ups")
    public ResponseEntity<FollowUpQueueSnapshot> enqueueFollowUp(
            @PathVariable String sessionId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody FollowUpCreateRequest request) {
        FollowUpQueueService.EnqueueResult result = followUpQueueService.enqueue(
                sessionId, TenantContext.getUserId(), TenantContext.getWorkspaceId(),
                idempotencyKey == null ? null : idempotencyKey.trim(), request);
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.ACCEPTED)
                .body(result.snapshot());
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/sessions/{sessionId}/follow-ups/continue")
    public ResponseEntity<FollowUpQueueSnapshot> continueFollowUpQueue(@PathVariable String sessionId) {
        return queries.continueFollowUpQueue(sessionId);
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping(path = "/api/v1/events", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter events(
            @org.springframework.web.bind.annotation.RequestParam(name = "sessionId") String sessionId,
            @org.springframework.web.bind.annotation.RequestParam(name = "asParticipantId", required = false)
            String asParticipantId,
            @RequestHeader(name = "X-XH-SSE-Connection-Id", required = false) String connectionId,
            @RequestHeader(name = "X-Workspace-Id", required = false) String workspaceHeader) {
        return queries.events(sessionId, asParticipantId, connectionId, workspaceHeader);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/chat")
    public ResponseEntity<Map<String, Object>> chat(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyHeader,
            @RequestHeader(value = "X-Workspace-Id", required = false) String workspaceHeader,
            @RequestBody Map<String, Object> request) {
        return new ChatRunSubmission(this, idempotencyHeader, workspaceHeader, request).handle();
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/chat/runs/{runId}")
    public ResponseEntity<Map<String, Object>> getRunStatus(@PathVariable String runId) {
        return queries.getRunStatus(runId);
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/chat/runs/{runId}/attempts")
    public ResponseEntity<Map<String, Object>> getRunAttempts(@PathVariable String runId) {
        return queries.getRunAttempts(runId);
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/chat/sessions/{sessionId}/runs")
    public ResponseEntity<Map<String, Object>> listSessionRuns(
            @PathVariable String sessionId,
            @org.springframework.web.bind.annotation.RequestParam(name = "page", defaultValue = "0") int page,
            @org.springframework.web.bind.annotation.RequestParam(name = "size", defaultValue = "100") int size) {
        return queries.listSessionRuns(sessionId, page, size);
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/chat/sessions/{sessionId}/dispatch-queue")
    public ResponseEntity<Map<String, Object>> getSessionDispatchQueue(@PathVariable String sessionId) {
        return queries.getSessionDispatchQueue(sessionId);
    }

    @PreAuthorize("isAuthenticated()")
    @GetMapping("/api/v1/chat/sessions/{sessionId}/monitor")
    public ResponseEntity<Map<String, Object>> getSessionMonitor(@PathVariable String sessionId) {
        return queries.getSessionMonitor(sessionId);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/api/v1/chat/runs/{runId}/cancel")
    public ResponseEntity<Map<String, Object>> cancelRun(
            @PathVariable String runId,
            @RequestBody(required = false) Map<String, Object> request) {
        return queries.cancelRun(runId, request);
    }

    @GetMapping("/api/v1/health")
    public Map<String, Object> health() {
        return Map.of("status", "UP", "service", "xihe-control-plane",
                "timestamp", System.currentTimeMillis());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    void onSpawnRunDispatchRequested(SpawnRunDispatchRequestedEvent event) {
        DispatchOutcome outcome;
        try {
            outcome = dispatchSpawnRunDetailed(event.childRunId());
        } catch (RuntimeException e) {
            outcome = DispatchOutcome.refused("handoff_failed:" + e.getClass().getSimpleName());
        }
        logger.info("[LIFECYCLE] service=cp event=spawn_dispatch_result parentRunId={} childRunId={} dispatched={} reason={}",
                event.parentRunId(), event.childRunId(), outcome.dispatched(), outcome.reason());
        if (!outcome.dispatched()) {
            lifecycle.terminalizeRefusedDispatch(event.childRunId(), event.childRunId(),
                    "SPAWN_DISPATCH_REFUSED", outcome.reason());
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    void onContinuationRunDispatchRequested(ContinuationRunDispatchRequestedEvent event) {
        try {
            boolean dispatched = dispatchContinuationRun(event);
            logger.info("[LIFECYCLE] service=cp event=continuation_dispatch_result sourceRunId={} runId={} dispatched={}",
                    event.sourceRunId(), event.continuationRunId(), dispatched);
        } catch (RuntimeException e) {
            logger.error("[LIFECYCLE] service=cp event=continuation_dispatch_failed sourceRunId={} runId={} failureType={}",
                    event.sourceRunId(), event.continuationRunId(), e.getClass().getSimpleName(), e);
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    void onScheduledRunDispatchRequested(ScheduledRunDispatchRequestedEvent event) {
        DispatchOutcome outcome;
        try {
            outcome = dispatchScheduledRunDetailed(event.runId());
        } catch (RuntimeException e) {
            outcome = DispatchOutcome.refused("handoff_failed:" + e.getClass().getSimpleName());
        }
        logger.info("[LIFECYCLE] service=cp event=scheduled_dispatch_result sessionId={} runId={} dispatched={} reason={}",
                event.sessionId(), event.runId(), outcome.dispatched(), outcome.reason());
        if (!outcome.dispatched()) {
            lifecycle.terminalizeRefusedDispatch(event.sessionId(), event.runId(),
                    "SCHEDULED_DISPATCH_REFUSED", outcome.reason());
        }
    }

    /**
     * task-1265 split regression: the admitted Follow-up child must be dispatched after commit.
     * Without this listener the child stays {@code accepted} and the queue stalls.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    void onFollowUpChildAdmitted(FollowUpChildAdmittedEvent event) {
        lifecycle.dispatchFollowUpChild(event);
    }

    boolean dispatchContinuationRun(ContinuationRunDispatchRequestedEvent event) {
        return lifecycle.dispatchContinuationRun(event);
    }

    public boolean dispatchSpawnRun(String runId) {
        return dispatchSpawnRunDetailed(runId).dispatched();
    }

    DispatchOutcome dispatchSpawnRunDetailed(String runId) {
        return lifecycle.dispatchSpawnRunDetailed(runId);
    }

    /** task-2279: dispatch a parent Run parked by the spawn/join wakeup. */
    @Override
    public SpawnJoinDispatcher.Outcome dispatch(RunDispatchQueue.SpawnJoinResume payload) {
        DispatchOutcome outcome = spawnJoinDispatch.dispatch(payload);
        return outcome.dispatched()
                ? SpawnJoinDispatcher.Outcome.ok()
                : SpawnJoinDispatcher.Outcome.refused(outcome.reason());
    }

    public boolean dispatchScheduledRun(String runId) {
        return dispatchScheduledRunDetailed(runId).dispatched();
    }

    DispatchOutcome dispatchScheduledRunDetailed(String runId) {
        return lifecycle.dispatchScheduledRunDetailed(runId);
    }

    @org.springframework.context.event.EventListener
    void onFollowUpQueueWakeup(FollowUpQueueWakeupEvent event) {
        queries.onFollowUpQueueWakeup(event);
    }

    static String metricOutcome(String status) {
        return "succeeded".equals(status)
                ? com.cc01cc.p.xihe.cp.observability.CpBusinessMetrics.OUTCOME_SUCCEEDED
                : com.cc01cc.p.xihe.cp.observability.CpBusinessMetrics.OUTCOME_FAILED;
    }

    static void putParentRunId(Map<String, Object> agentRequest, String parentRunId) {
        ChatRunDiagnostics.putParentRunId(agentRequest, parentRunId);
    }

    void countRunStarted(String runId) {
        lifecycle.countRunStarted(runId);
    }

    void countRunRejected(String runId, String errorCode) {
        lifecycle.countRunRejected(runId, errorCode);
    }

    tools.jackson.databind.JsonNode leaseCapFor(com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService.Responder responder, String workspaceId, String sessionId) {
        return lifecycle.leaseCapFor(responder, workspaceId, sessionId);
    }

    /**
     * task-1200: one virtual thread per run. The factory stays here so the source gate
     * {@code ChatControllerRunWorkerThreadTest} keeps observing the real construction site.
     */
    Thread startRunWorker(ChatRunExecContext ctx) {
        return Thread.ofVirtual().name("xihe-chat-" + ctx.runId).unstarted(() -> execution.runWorker(ctx));
    }

    void dispatchRelayedEvent(String sessionId, String eventName, String payload, String runId,
                              String requestId, String userId, String workspaceId,
                              com.cc01cc.p.xihe.cp.mcp.McpRelayToolRecorder.RunState runState) {
        approval.dispatchRelayedEvent(sessionId, eventName, payload, runId, requestId, userId,
                workspaceId, runState);
    }

    record DispatchOutcome(boolean dispatched, String reason) {
        static DispatchOutcome ok() {
            return new DispatchOutcome(true, "dispatched");
        }

        static DispatchOutcome refused(String reason) {
            return new DispatchOutcome(false, reason);
        }
    }
}
