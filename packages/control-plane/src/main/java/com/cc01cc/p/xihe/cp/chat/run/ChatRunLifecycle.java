package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.context.summary.SummaryProvider;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.event.EventKeys;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.status.RequestQueue;
import tools.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.http.HttpStatus;

/** Split out of ChatController (task-1265); reaches the controller through {@code c}. */
class ChatRunLifecycle {
    private final ChatController c;

    ChatRunLifecycle(ChatController c) {
        this.c = c;
    }

    void countRunStarted(String runId) {
        if (c.businessMetrics != null) {
            c.businessMetrics.runStarted(runId);
        }
    }

    void countRunFinished(String runId, String outcome, String errorCode) {
        if (c.businessMetrics != null) {
            c.businessMetrics.runFinished(runId, outcome, errorCode);
        }
    }

    void countRunRejected(String runId, String errorCode) {
        if (c.businessMetrics != null) {
            c.businessMetrics.runRejected(runId, errorCode);
        }
    }

    boolean transitionRun(String runId, List<String> expectedStatuses, String status,
                                  String outcome, String errorCode, String errorDetail,
                                  int tokenCount, int assistantChars) {
        return c.chatRunLifecycleService.transition(runId, expectedStatuses, status, outcome,
                errorCode, errorDetail, tokenCount, assistantChars, null);
    }

    boolean transitionRun(String runId, List<String> expectedStatuses, String status,
                                  String outcome, String errorCode, String errorDetail,
                                  int tokenCount, int assistantChars, Object usagePayload,
                                  String budgetDimension) {
        return c.chatRunLifecycleService.transition(runId, expectedStatuses, status, outcome,
                errorCode, errorDetail, tokenCount, assistantChars, usagePayload, budgetDimension);
    }

    boolean transitionRun(String runId, List<String> expectedStatuses, String status,
                                  String outcome, String errorCode, String errorDetail,
                                  int tokenCount, int assistantChars, Object usagePayload,
                                  String budgetDimension, JsonNode contextTruncation) {
        return c.chatRunLifecycleService.transition(runId, expectedStatuses, status, outcome,
                errorCode, errorDetail, tokenCount, assistantChars, usagePayload, budgetDimension,
                contextTruncation);
    }

    boolean acquireRun(String sessionId, String runId) {
        return c.activeRunRegistry.claim(sessionId, runId);
    }

    boolean acquireLeaseForExistingRun(String runId) {
        return c.chatRunLifecycleService.tryAcquireLease(
                UUID.fromString(runId),
                instanceId(),
                Instant.now().plus(ChatController.LEASE_TTL),
                Instant.now()) > 0;
    }

    void releaseRun(String sessionId, String runId, String reason) {
        boolean dbReleased = c.chatRunLifecycleService.releaseLease(UUID.fromString(runId), instanceId()) > 0;
        boolean memoryReleased = c.activeRunRegistry.release(sessionId, runId);
        c.eventPublisher.publishEvent(new FollowUpQueueWakeupEvent(sessionId));
        // PLAN-0352 T1.2：唤醒会话删除路径的 release 等待位（终态投递在此之后已完成）。
        c.chatRunCancellationService.onRunReleased(runId);
        if (dbReleased || memoryReleased) {
            ChatController.logger.info("[LIFECYCLE] service=cp event=chat_run_lease_released sessionId={} runId={} reason={} dbReleased={} memoryReleased={}",
                    sessionId, runId, reason, dbReleased, memoryReleased);
        } else {
            ChatController.logger.debug("[LIFECYCLE] service=cp event=chat_run_lease_release_ignored sessionId={} runId={} reason={}",
                    sessionId, runId, reason);
        }
    }

    String instanceId() {
        return currentInstanceId();
    }

    static String currentInstanceId() {
        return ChatController.INSTANCE_ID;
    }

    boolean dispatchContinuationRun(ContinuationRunDispatchRequestedEvent event) {
        ChatRunReadService.ContinuationDispatchRun run = c.chatRunReadService
                .findContinuationDispatchRun(event.continuationRunId()).orElse(null);
        if (run == null || !ChatRun.ORIGIN_USER_SUBMISSION.equals(run.origin())
                || !"accepted".equals(run.status()) || run.continuation() == null
                || !event.sourceRunId().equals(run.continuation().sourceRunId())) {
            return false;
        }
        boolean appendsMessage = ChatRunContinuationRequest.APPEND_USER_TURN.equals(run.continuation().mode());
        boolean resumesPending = ChatRunContinuationRequest.RESUME_PENDING.equals(run.continuation().mode());
        if ((!appendsMessage && !resumesPending) || appendsMessage != (run.userMessageId() != null)) {
            throw new IllegalStateException("Continuation Run mode and user Message provenance do not match");
        }

        Session session;
        try {
            session = c.sessionService.requireCurrent(run.sessionId(), run.userId(), run.workspaceId());
        } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
            throw new IllegalStateException("Committed continuation Session is no longer dispatchable", e);
        }
        MessageReadService.DispatchMessage userMessage = appendsMessage
                ? c.messageReadService.findDispatchMessage(run.userMessageId()).orElse(null) : null;
        if (session == null || !run.userId().equals(session.getUserId())
                || !run.workspaceId().equals(session.getWorkspaceId())
                || appendsMessage && (userMessage == null
                    || !run.id().equals(userMessage.runId())
                    || !run.sessionId().equals(userMessage.sessionId()))) {
            throw new IllegalStateException("Committed continuation Run is missing its Session or user Message");
        }

        String sessionId = run.sessionId();
        if (!c.activeRunRegistry.claim(sessionId, run.id())) {
            return false;
        }
        if (!acquireLeaseForExistingRun(run.id())) {
            c.activeRunRegistry.release(sessionId, run.id());
            return false;
        }
        try {
            ChatRunContinuation continuation = new ChatRunContinuation(
                    run.continuation(), event.completedToolCallIds());
            c.execution.execAsync(sessionId, userMessage == null ? "" : userMessage.content(),
                    run.provider(), run.model(), run.toolMode(), Map.of(), List.of(),
                    run.userId(), run.workspaceId(), run.id(), run.id(), null, continuation, null);
            return true;
        } catch (RuntimeException e) {
            releaseRun(sessionId, run.id(), "continuation_dispatch_handoff_failed");
            throw e;
        }
    }

    ChatController.DispatchOutcome dispatchSpawnRunDetailed(String runId) {
        ChatRunReadService.DispatchRun run = c.chatRunReadService.findDispatchRun(runId).orElse(null);
        if (run == null) {
            return ChatController.DispatchOutcome.refused("run_missing");
        }
        if (!ChatRun.ORIGIN_SPAWN.equals(run.origin())) {
            return ChatController.DispatchOutcome.refused("origin_not_spawn:" + run.origin());
        }
        if (!"accepted".equals(run.status())) {
            return ChatController.DispatchOutcome.refused("status_not_dispatchable:" + run.status());
        }
        Session session;
        try {
            session = c.sessionService.requireCurrent(run.sessionId(), run.userId(), run.workspaceId());
        } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
            return ChatController.DispatchOutcome.refused("session_not_dispatchable:" + e.getCode());
        }
        MessageReadService.DispatchMessage userMessage = run.userMessageId() == null
                ? null : c.messageReadService.findDispatchMessage(run.userMessageId()).orElse(null);
        if (session == null) {
            return ChatController.DispatchOutcome.refused("session_missing");
        }
        if (userMessage == null || !run.id().equals(userMessage.runId())
                || !run.sessionId().equals(userMessage.sessionId())
                || !run.userId().equals(session.getUserId())
                || !run.workspaceId().equals(session.getWorkspaceId())) {
            return ChatController.DispatchOutcome.refused("user_message_mismatch");
        }
        if (!Session.KIND_SPAWN.equals(session.getKind())) {
            return ChatController.DispatchOutcome.refused("child_session_kind:" + session.getKind());
        }

        String sessionId = run.sessionId();
        if (!c.activeRunRegistry.claim(sessionId, runId)) {
            return ChatController.DispatchOutcome.refused("already_claimed");
        }
        if (!acquireLeaseForExistingRun(runId)) {
            c.activeRunRegistry.release(sessionId, runId);
            return ChatController.DispatchOutcome.refused("lease_not_acquired");
        }
        try {
            c.execution.execAsync(sessionId, userMessage.content(), run.provider(), run.model(), run.toolMode(),
                    Map.of(), List.of(), run.userId(), run.workspaceId(), runId, runId, null, null, null);
            return ChatController.DispatchOutcome.ok();
        } catch (RuntimeException e) {
            releaseRun(sessionId, runId, "spawn_dispatch_handoff_failed");
            return ChatController.DispatchOutcome.refused("handoff_failed:" + e.getClass().getSimpleName());
        }
    }

    ChatController.DispatchOutcome dispatchScheduledRunDetailed(String runId) {
        ChatRunReadService.DispatchRun run = c.chatRunReadService.findDispatchRun(runId).orElse(null);
        if (run == null) {
            return ChatController.DispatchOutcome.refused("run_missing");
        }
        if (!ChatRun.ORIGIN_SCHEDULED.equals(run.origin())) {
            return ChatController.DispatchOutcome.refused("origin_not_scheduled:" + run.origin());
        }
        if (!"accepted".equals(run.status())) {
            return ChatController.DispatchOutcome.refused("status_not_dispatchable:" + run.status());
        }
        Session session;
        try {
            session = c.sessionService.requireCurrent(run.sessionId(), run.userId(), run.workspaceId());
        } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
            return ChatController.DispatchOutcome.refused("session_not_dispatchable:" + e.getCode());
        }
        MessageReadService.DispatchMessage userMessage = run.userMessageId() == null
                ? null : c.messageReadService.findDispatchMessage(run.userMessageId()).orElse(null);
        if (session == null) {
            return ChatController.DispatchOutcome.refused("session_missing");
        }
        if (userMessage == null || !run.id().equals(userMessage.runId())
                || !run.sessionId().equals(userMessage.sessionId())
                || !run.userId().equals(session.getUserId())
                || !run.workspaceId().equals(session.getWorkspaceId())) {
            return ChatController.DispatchOutcome.refused("user_message_mismatch");
        }

        String sessionId = run.sessionId();
        if (!c.activeRunRegistry.claim(sessionId, runId)) {
            return ChatController.DispatchOutcome.refused("already_claimed");
        }
        if (!acquireLeaseForExistingRun(runId)) {
            c.activeRunRegistry.release(sessionId, runId);
            return ChatController.DispatchOutcome.refused("lease_not_acquired");
        }
        try {
            c.execution.execAsync(sessionId, userMessage.content(), run.provider(), run.model(), run.toolMode(),
                    Map.of(), List.of(), run.userId(), run.workspaceId(), runId, runId, null, null, null);
            return ChatController.DispatchOutcome.ok();
        } catch (RuntimeException e) {
            releaseRun(sessionId, runId, "scheduled_dispatch_handoff_failed");
            return ChatController.DispatchOutcome.refused("handoff_failed:" + e.getClass().getSimpleName());
        }
    }

    void dispatchFollowUpChild(FollowUpChildAdmittedEvent event) {
        c.followUpDispatch.dispatch(event);
    }

    void terminalizeRefusedDispatch(String sessionId, String runId, String errorCode, String reason) {
        boolean failed = c.chatRunLifecycleService.transition(runId, List.of("accepted"), "failed",
                "dispatch_refused", errorCode, reason, 0, 0, null);
        ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_run_dispatch_refused_terminal runId={} errorCode={} reason={} terminalized={}",
                runId, errorCode, reason, failed);
        c.chatRunLifecycleService.releaseLease(UUID.fromString(runId), instanceId());
        String registrySessionId = sessionId;
        if (registrySessionId == null) {
            registrySessionId = c.chatRunReadService.findDispatchRun(runId)
                    .map(ChatRunReadService.DispatchRun::sessionId).orElse(null);
        }
        if (registrySessionId != null) {
            c.activeRunRegistry.release(registrySessionId, runId);
        }
    }

    String runStatus(String runId) {
        return c.chatRunReadService.statusOrNull(runId);
    }

    void sendRunErrorAndDone(String sessionId, String requestId, String runId,
                                     String errorCode, String detail, String outcome,
                                     AtomicBoolean terminalSent) {
        if (!terminalSent.compareAndSet(false, true)) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_run_terminal_ignored requestId={} sessionId={} runId={} errorCode={} reason=terminal_already_sent",
                    requestId, sessionId, runId, errorCode);
            return;
        }
        String terminalStatus = "ambiguous".equals(outcome) ? "ambiguous" : "failed";
        boolean transitioned = transitionRun(runId,
                List.of("accepted", "queued", "running", "streaming", "awaiting_approval", "dispatching"),
                terminalStatus, outcome, errorCode, detail, 0, 0);
        if (!transitioned) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_run_terminal_emit_suppressed runId={} errorCode={} reason=terminal_not_committed",
                    runId, errorCode);
            return;
        }
        // PLAN-0706: the detail key is OMITTED (never null) when CP has no localized copy; the UI
        // renders humanizeErrorCode(code) instead of an English fallback sentence.
        Map<String, Object> errorEvent = new java.util.LinkedHashMap<>();
        errorEvent.put("code", errorCode);
        errorEvent.put("requestId", requestId);
        errorEvent.put("runId", runId);
        if (detail != null && !detail.isBlank()) {
            errorEvent.put("detail", detail);
        }
        errorEvent.put("retryable", c.diagnostics.isRetryableError(errorCode));
        errorEvent.put("outcome", outcome);
        errorEvent.put("type", "error");
        c.sseManager.send(sessionId, EventKeys.ERROR.key(), errorEvent, participantIdFor(runId));
        c.sseManager.send(sessionId, EventKeys.DONE.key(), Map.of(
                "type", "done",
                "requestId", requestId,
                "runId", runId,
                "errorCode", errorCode,
                "outcome", outcome,
                "synthetic", true), participantIdFor(runId));
    }

    String participantIdFor(String runId) {
        return runId == null ? null : c.runParticipants.get(runId);
    }

    JsonNode leaseCapFor(SessionParticipantService.Responder responder, String workspaceId,
                         String sessionId) {
        if (responder == null || responder.principalId() == null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "AGENT_PRINCIPAL_MISSING",
                    "Chat run has no Agent principal to bound the credential lease");
        }
        if (workspaceId == null) {
            // PLAN-0647 D-697: pure-chat has no tool face, so the credential lease cap is an
            // explicit EMPTY array (zero capability) — never null, which the lease contract reads as
            // "uncapped". This is a DIFFERENT object from the authorization snapshot: the snapshot
            // stays null (D-686, "not applicable"), the lease cap is [] (D-697, "zero grants").
            return c.objectMapper.createArrayNode();
        }
        UUID workspaceUuid = UUID.fromString(workspaceId);
        JsonNode responderCap = c.participantCapabilityService.resolveParticipantCap(responder, workspaceUuid);
        // task-2197: the lease cap follows the Session's first default-TO Agent. With no default
        // target the Session has no answering authority, so the cap stays empty (fail closed).
        UUID defaultToPrincipalId = c.sessionParticipantService
                .defaultToPrincipalIdFor(UUID.fromString(sessionId)).orElse(null);
        if (defaultToPrincipalId == null) {
            return c.objectMapper.createArrayNode(); // fail closed; null would mean "uncapped"
        }
        if (defaultToPrincipalId.equals(responder.principalId())) {
            return responderCap;
        }
        // responderFor(sessionId, null) is the first default-TO Agent, so its principalKind is the
        // real one — a HUMAN responder must go through the projection branch, not the AGENT cap.
        SessionParticipantService.Responder defaultTo = c.sessionParticipantService
                .responderFor(UUID.fromString(sessionId), null);
        if (defaultTo == null || defaultTo.principalId() == null
                || !defaultToPrincipalId.equals(defaultTo.principalId())) {
            return c.objectMapper.createArrayNode(); // fail closed; null would mean "uncapped"
        }
        JsonNode defaultToCap = c.participantCapabilityService.resolveParticipantCap(defaultTo, workspaceUuid);
        return c.participantCapabilityService.intersectCapWithCeiling(responderCap, defaultToCap);
    }

    boolean tryOverflowRecovery(String sessionId, String workspaceId, String userId,
                                        String requestId, String runId, String model,
                                        AtomicBoolean terminalSent,
                                        SummaryProvider.RunSummaryConfig summaryConfig) {
        try {
            WindowConfig window = resolveMaxInputTokens(userId, workspaceId, model);
            Long maxInputTokens = window.configured() ? window.tokens() : null;
            c.contextService.compactForOverflow(sessionId, workspaceId, userId, runId, summaryConfig);
            // PLAN-0410 T2.3 (matrix §4): overflow_retry is run-scoped — the
            // durable correlation lets CP derive its branch on append.
            c.contextService.appendEvent(sessionId, workspaceId, userId, "context.overflow_retry", Map.of(
                    "runId", runId == null ? "" : runId,
                    "requestId", requestId == null ? "" : requestId,
                    "maxInputTokens", window.configured() ? window.tokens() : 0), runId);
            c.sseManager.send(sessionId, EventKeys.CONTEXT_OVERFLOW_RETRY.key(), Map.of(
                    "type", "context_overflow_retry",
                    "requestId", requestId == null ? "" : requestId,
                    "runId", runId == null ? "" : runId,
                    "message", "上下文超限，已压缩并重试一次"));
            ChatController.logger.info("[LIFECYCLE] service=cp event=chat_overflow_recovery sessionId={} runId={} maxInputTokens={}",
                    sessionId, runId, maxInputTokens);
            // ContextService.preflightRetryAfterOverflow documents null as "no operator-configured
            // window": prefer the window the provider reported for this session, then its own
            // conservative last resort. The configured flag makes that choice explicit instead of
            // relying on a null that could equally have meant "lookup failed".
            return c.contextService.preflightRetryAfterOverflow(sessionId, maxInputTokens, runId);
        } catch (Exception e) {
            ChatController.logger.error("[LIFECYCLE] service=cp event=chat_overflow_recovery_failed sessionId={} runId={}",
                    sessionId, runId, e);
            return false;
        }
    }

    /** {@code configured=false} means the operator never set a window; see {@link #tryOverflowRecovery}. */
    record WindowConfig(boolean configured, Long tokens) {
        static WindowConfig unconfigured() {
            return new WindowConfig(false, null);
        }

        static WindowConfig of(long tokens) {
            return new WindowConfig(true, tokens);
        }
    }

    /**
     * task-1537 item 4: resolves the <b>operator-configured</b> model window only.
     *
     * <p>{@code resolveConfigured} deliberately excludes the declared {@code config_keys.default}
     * (128000 for {@code model-config.defaults.maxInputTokens}). Falling back to that default here
     * would always answer 128000 and shadow the window the provider actually reported for a
     * 1M-token model — the very regression the deleted {@code READ_FACE_DEFAULTS} comment warned
     * about. Absence is therefore returned as an explicit {@code configured=false}, never as an
     * ambiguous null.</p>
     */
    WindowConfig resolveMaxInputTokens(String userId, String workspaceId, String model) {
        try {
            UUID user = c.diagnostics.uuidOrNull(userId);
            UUID workspace = c.diagnostics.uuidOrNull(workspaceId);
            if (model != null && !model.isBlank()) {
                String modelsJson = c.configService.resolveConfigured("model-config", "models", user, workspace);
                if (modelsJson != null && !modelsJson.isBlank()) {
                    var models = c.objectMapper.readTree(modelsJson);
                    var modelNode = models.path(model);
                    if (modelNode.hasNonNull("maxInputTokens")) {
                        return WindowConfig.of(modelNode.get("maxInputTokens").asLong());
                    }
                }
            }
            String defaultsJson = c.configService.resolveConfigured("model-config", "defaults", user, workspace);
            if (defaultsJson != null && !defaultsJson.isBlank()) {
                var defaults = c.objectMapper.readTree(defaultsJson);
                if (defaults.hasNonNull("maxInputTokens")) {
                    return WindowConfig.of(defaults.get("maxInputTokens").asLong());
                }
            }
        } catch (Exception e) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=context_policy_max_input_tokens_unresolved model={} error={}",
                    model, e.getMessage());
        }
        return WindowConfig.unconfigured();
    }


    boolean deliverQueuedRequest(RequestQueue.QueuedRequest req) {
        String requestId = c.diagnostics.nonBlankOrGenerated(req.requestId());
        String runId = c.diagnostics.nonBlankOrGenerated(req.runId());
        // task-131: this run was parked by this process, so the local claim it still holds is a
        // handoff, not a duplicate dispatch. resumeHandedOff() takes back only parked runs; a run
        // that is genuinely ACTIVE still answers false here.
        if (!c.activeRunRegistry.resumeHandedOff(req.sessionId(), runId)
                || !acquireLeaseForExistingRun(runId)) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_sse_rejected requestId={} sessionId={} runId={} errorCode=CHAT_IN_PROGRESS",
                    requestId, req.sessionId(), runId);
            markQueuedRequestFailed(req, requestId, "CHAT_IN_PROGRESS", "A chat run is already active for this session");
            return false;
        }
        ChatController.logger.info("[LIFECYCLE] service=cp event=requestRedelivered requestId={} sessionId={} runId={} outcome=accepted",
                requestId, req.sessionId(), runId);
        c.execution.execAsync(req.sessionId(), req.content(), req.provider(), req.model(), req.toolMode(),
                req.toolTimeouts(), req.attachments(),
                req.userId(), req.workspaceId(), requestId, runId, null, null, null);
        return true;
    }

    void markQueuedRequestUnavailable(RequestQueue.QueuedRequest req) {
        markQueuedRequestFailed(req, c.diagnostics.nonBlankOrGenerated(req.requestId()), "AGENT_UNAVAILABLE",
                "Queued chat request could not be delivered");
    }

    void drainQueuedRequests() {
        c.requestQueue.drain(this::deliverQueuedRequest, this::markQueuedRequestUnavailable);
    }

    void markQueuedRequestFailed(RequestQueue.QueuedRequest request, String requestId,
                                         String errorCode, String detail) {
        String runId = request.runId();
        if (runId == null || runId.isBlank()) {
            return;
        }
        releaseRun(request.sessionId(), runId, "queue_drop");
        sendRunErrorAndDone(
                request.sessionId(), requestId, runId, errorCode, detail, "error", new AtomicBoolean(false));
    }

    void recordContextFingerprint(String runId, String sessionId, String userId, String workspaceId,
                                          ChatRunReadService.ExecutionRun persistedRun, String content,
                                          Map<String, Object> componentSources, String agentInstructions,
                                          Map<String, Object> runConfig,
                                          Map<String, Object> agentRequest) {
        try {
            c.contextFingerprintRecorder.recordFirstDispatch(new ContextFingerprintRecorder.RecordInput(
                    runId, sessionId, persistedRun.branchId(), userId, workspaceId,
                    persistedRun.context().contextTemplateSnapshot(),
                    persistedRun.context().skillsSnapshot(),
                    content, componentSources, agentInstructions,
                    runConfig, agentRequest));
        } catch (RuntimeException exception) {
            ChatController.logger.warn("[CONTEXT-FINGERPRINT] event=record_failed runId={} reason={}",
                    runId, exception.getClass().getSimpleName());
        }
    }
}
