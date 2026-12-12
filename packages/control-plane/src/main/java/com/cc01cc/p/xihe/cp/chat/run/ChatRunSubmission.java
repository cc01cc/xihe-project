package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import com.cc01cc.p.xihe.cp.status.HealthMonitor;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import org.springframework.http.HttpStatus;
import com.cc01cc.p.xihe.cp.status.CircuitBreaker;
import org.springframework.http.MediaType;

final class ChatRunSubmission {
    private static final org.slf4j.Logger logger =
            org.slf4j.LoggerFactory.getLogger(ChatRunSubmission.class);
    final ChatController c;
    final Map<String, Object> request;
    final String idempotencyHeader;
    final String workspaceHeader;
    String userId;
    String workspaceId;
    String sessionId;
    String branchId;
    String content;
    String responderParticipantId;
    List<UUID> ccParticipantIds;
    List<UUID> toParticipantIds;
    boolean explicitNoResponder;
    String provider;
    String model;
    String toolMode;
    com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy.PerCallMap perCallTimeouts;
    Session workspacelessSession;
    String idempotencyKey;
    SessionParticipant toRunOwner;
    SessionParticipantService.Responder responder;
    List<SessionParticipantService.Responder> responders;
    boolean messageOnly;
    String requestId;
    String runId;
    boolean transportOnlyFailure;
    Session session;
    List<String> attachmentIds;
    List<AttachmentInfo> attachmentInfos;
    String attachmentsJson;
    String requestHash;
    com.cc01cc.p.xihe.cp.chat.ChatProviderLeasePort.Admission admission;
    com.cc01cc.p.xihe.cp.policy.ResourceGovernor.RunAdmission runAdmission;
    List<com.cc01cc.p.xihe.cp.policy.ResourceGovernor.Lease> admittedLeases;
    boolean handedOff;
    ChatRun chatRun;
    Message userMessage;
    boolean boundAtSubmissionAdmission;
    String frozenProvider;
    String frozenModel;
    String frozenConnectionId;
    Long frozenConnectionRevision;
    ChatRunSubmission(ChatController c, String idempotencyHeader, String workspaceHeader,
                      Map<String, Object> request) {
        this.c = c;
        this.idempotencyHeader = idempotencyHeader;
        this.workspaceHeader = workspaceHeader;
        this.request = request;
    }
    ResponseEntity<Map<String, Object>> handle() {
        ChatRunSubmissionFlow flow = new ChatRunSubmissionFlow(this);
        ResponseEntity<Map<String, Object>> early = parseShape();
        if (early != null) {
            return early;
        }
        early = authorizeWorkspace();
        if (early != null) {
            return early;
        }
        early = flow.authorizeTargets();
        if (early != null) {
            return early;
        }
        early = prepare();
        if (early != null) {
            return early;
        }
        early = flow.acquire();
        if (early != null) {
            return early;
        }
        try {
            early = flow.submit();
            if (early != null) {
                return early;
            }
            return flow.dispatch();
        } finally {
            if (!handedOff) {
                c.governor.releaseRun(runId);
                c.lifecycle.releaseRun(sessionId, runId, "chat_handoff_failed");
            }
        }
    }
    private ResponseEntity<Map<String, Object>> parseCc() {
        Object rawCc = request.get("cc");
        ccParticipantIds = null;
        if (rawCc == null) {
            return null;
        }
        if (!(rawCc instanceof List<?> ccList)) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "cc must be an array of participant UUID strings");
        }
        List<UUID> parsedCc = new ArrayList<>();
        Set<String> seenCc = new HashSet<>();
        for (Object item : ccList) {
            if (!(item instanceof String ccValue) || ccValue.isBlank()) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST", "cc entries must be participant UUID strings");
            }
            try {
                UUID ccId = UUID.fromString(ccValue.trim());
                if (seenCc.add(ccId.toString())) {
                    parsedCc.add(ccId);
                }
            } catch (IllegalArgumentException invalidCc) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST", "cc entries must be participant UUID strings");
            }
        }
        ccParticipantIds = parsedCc;
        return null;
    }
    ResponseEntity<Map<String, Object>> parseShape() {
        userId = TenantContext.getUserId();
        workspaceId = TenantContext.getWorkspaceId();
        if (userId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        sessionId = (String) request.get("sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "sessionId is required");
        }
        Object rawBranchId = request.get("branchId");
        if (!(rawBranchId instanceof String branchValue) || branchValue.isBlank()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId is required");
        }
        try {
            branchId = UUID.fromString(branchValue).toString();
        } catch (IllegalArgumentException invalidBranchId) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "branchId must be a UUID");
        }
        content = (String) request.getOrDefault("content", "");
        ResponseEntity<Map<String, Object>> ccFailure = parseCc();
        if (ccFailure != null) {
            return ccFailure;
        }
        Object rawTargets = request.get(ChatToTargets.FIELD);
        boolean toAbsent = ChatToTargets.isAbsent(rawTargets);
        explicitNoResponder = false;
        try {
            toParticipantIds = ChatToTargets.parse(rawTargets);
        } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
        if (toAbsent) {
            try {
                toParticipantIds = c.sessionParticipantService.defaultToParticipantIds(
                        UUID.fromString(sessionId));
            } catch (IllegalArgumentException malformedSession) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST", "sessionId must be a UUID");
            }
        }
        provider = (String) request.get("provider");
        model = (String) request.get("model");
        perCallTimeouts = 
                c.toolTimeoutPolicy.validatePerCallMap(request.get("toolTimeouts"));
        if (!perCallTimeouts.valid()) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", perCallTimeouts.error());
        }
        workspacelessSession = null;
        if (workspaceHeader == null) {
            Session rowProbe;
            try {
                rowProbe = c.sessionService.requireOwnedSession(sessionId, userId);
            } catch (CpApiException e) {
                return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
            }
            if (rowProbe.getWorkspaceId() == null) {
                workspacelessSession = rowProbe;
                workspaceId = null;
            } else if (workspaceId == null) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                        "WORKSPACE_CONTEXT_REQUIRED",
                        "This Session belongs to a workspace; send X-Workspace-Id");
            }
        }
        if (workspacelessSession != null) {
            if (!c.support.extractAttachmentIds(request).isEmpty()) {
                return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                        "WORKSPACE_LESS_FEATURE_FORBIDDEN",
                        "A workspace-less Session does not support attachments");
            }
        }
        idempotencyKey = idempotencyHeader == null || idempotencyHeader.isBlank()
                ? UUID.randomUUID().toString()
                : idempotencyHeader.trim();
        if (idempotencyKey.length() > 128) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Idempotency-Key exceeds 128 characters");
        }
        return null;
    }
    ResponseEntity<Map<String, Object>> authorizeWorkspace() {
        if (workspaceId != null && workspacelessSession == null) {
            try {
                c.sessionService.requireWorkspace(userId, workspaceId);
                c.sessionService.requireBackendUsableWorkspace(workspaceId);
            } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
                return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
            }
        }
        return null;
    }
    ResponseEntity<Map<String, Object>> prepare() {
        ChatMessageOnlyFlow.Routing routing = ChatMessageOnlyFlow.route(
                toParticipantIds,
                c.support.hasAgentRecipient(userId, workspaceId, sessionId),
                c.support.hasHumanOnlyTargetSelection(sessionId, toParticipantIds),
                ccParticipantIds != null && !ccParticipantIds.isEmpty());
        if (routing.recipientCheckRequired()) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "NO_RECIPIENT",
                    "This session has no agent recipient; add an agent before sending");
        }
        responders = routing.ordinaryMessage()
                ? List.of()
                : c.support.respondersFor(sessionId, responderParticipantId);
        responder = responders.isEmpty() ? null : responders.get(0);
        messageOnly = routing.ordinaryMessage();
        requestId = c.diagnostics.currentRequestId();
        runId = UUID.randomUUID().toString();
        if (!messageOnly && !c.sseManager.hasEmitter(sessionId)) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_sse_rejected requestId={} sessionId={} runId={} errorCode=SSE_SUBSCRIPTION_REQUIRED",
                    requestId, sessionId, runId);
            c.lifecycle.countRunRejected(runId, "SSE_SUBSCRIPTION_REQUIRED");
            return ProblemDetailsHandler.problemResponse(HttpStatus.CONFLICT, "SSE_SUBSCRIPTION_REQUIRED", "An active SSE subscription is required");
        }
        CircuitBreaker agentBreaker = messageOnly ? null : c.healthMonitor.getAgentBreaker();
        if (!messageOnly && !agentBreaker.allowRequest()) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_run_rejected requestId={} sessionId={} runId={} errorCode=AGENT_CIRCUIT_OPEN",
                    requestId, sessionId, runId);
            c.lifecycle.countRunRejected(runId, "AGENT_CIRCUIT_OPEN");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", "30")
                .contentType(MediaType.parseMediaType("application/problem+json"))
                .header("X-Request-Id", requestId)
                .body(Map.of(
                    "type", "https://xihe.dev/problems/agent-circuit-open",
                    "title", "Agent service temporarily unavailable",
                    "status", 503,
                    "code", "AGENT_CIRCUIT_OPEN",
                    "detail", "Agent service is temporarily unavailable, retry after 30 seconds",
                    "requestId", requestId
                ));
        }
        try {
            session = workspacelessSession != null
                    ? workspacelessSession
                    : c.sessionService.requireCurrent(sessionId, userId, workspaceId);
        } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
        workspaceId = session.getWorkspaceId();
        var grants = c.sessionGrantService == null ? null : c.sessionGrantService.getIfAvailable();
        toolMode = grants == null
                ? (workspaceId == null ? "none" : "workspace")
                : grants.effectiveToolMode(sessionId, userId, workspaceId).mode();
        if (session.getDeleteRequestedAt() != null) {
            return ProblemDetailsHandler.problemResponse(
                    HttpStatus.CONFLICT, "SESSION_DELETING", "Session deletion is in progress");
        }
        if (!messageOnly && toRunOwner != null) {
            String primaryAgentPrincipalId = toRunOwner.getPrincipalId() == null
                    ? null : toRunOwner.getPrincipalId().toString();
            try {
                if (c.chatSubmissionService.resolveEffectiveModelOrNull(
                        session, primaryAgentPrincipalId) == null) {
                    return c.diagnostics.llmNotConfiguredResponse(requestId, runId);
                }
            } catch (CpApiException configurationFailure) {
                return ProblemDetailsHandler.problemResponse(
                        configurationFailure.getStatus(), configurationFailure.getCode(),
                        configurationFailure.getMessage());
            }
            HealthMonitor.ServiceHealth agentHealth = c.healthMonitor.getAgentHealth();
            if ("down".equals(agentHealth.status())) {
                transportOnlyFailure = true;
            } else if (!"up".equals(agentHealth.status())) {
                return c.diagnostics.llmNotReadyResponse(
                        requestId, runId, agentHealth.llmReady());
            }
        }
        boundAtSubmissionAdmission =
                com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService.isModelBindingComplete(session);
        if (boundAtSubmissionAdmission) {
            frozenProvider = session.getModelProvider();
            frozenModel = session.getModelName();
            frozenConnectionId = session.getProviderConnectionId();
            frozenConnectionRevision = session.getConnectionRevision();
            provider = frozenProvider;
            model = frozenModel;
        }
        attachmentIds = c.support.extractAttachmentIds(request);
        try {
            attachmentInfos = attachmentIds.isEmpty()
                    ? List.of()
                    : c.chatAttachmentService.resolveForChatSubmission(
                            attachmentIds, sessionId, workspaceId, userId, session.getUserId());
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
        attachmentsJson = null;
        if (!attachmentInfos.isEmpty()) {
            try {
                List<Map<String, Object>> refs = new ArrayList<>();
                for (AttachmentInfo info : attachmentInfos) {
                    Map<String, Object> ref = new java.util.LinkedHashMap<>();
                    ref.put("fileId", info.getId());
                    ref.put("name", info.getName());
                    ref.put("type", info.getType());
                    ref.put("size", info.getSize());
                    refs.add(ref);
                }
                attachmentsJson = c.objectMapper.writeValueAsString(refs);
            } catch (Exception e) {
                ChatController.logger.error("Failed to serialize attachments session={}", sessionId, e);
                return ProblemDetailsHandler.problemResponse(HttpStatus.INTERNAL_SERVER_ERROR, "SERIALIZATION_FAILED", "Attachment serialization failed");
            }
        }
        requestHash = c.support.requestHash(content, provider, model, toolMode, attachmentIds,
                perCallTimeouts.values(), null, branchId,
                ChatToTargets.canonical(toParticipantIds));
        try {
            var replay = c.chatSubmissionService.findSubmissionReplay(
                    userId, sessionId, idempotencyKey, requestHash);
            if (replay.isPresent()) {
                return ResponseEntity.accepted().body(c.support.runResponse(replay.orElseThrow()));
            }
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
        if (messageOnly) {
            return ChatMessageOnlyFlow.submit(this);
        }
        admission = c.credentialLeases.admit(
                session.getProviderConnectionId(), provider, model, null);
        try {
            runAdmission = c.governor.acquireRun(workspaceId, com.cc01cc.p.xihe.cp.policy.ResourceKey.principalRef(
                    responder == null ? null : responder.principalKind(), responder == null ? null : responder.principalId(), userId));
        } catch (RuntimeException refused) {
            if (!admission.isEmpty()) {
                admission.leases().forEach(c.governor::release);
            }
            throw refused;
        }
        admittedLeases = 
                new ArrayList<>(admission.leases());
        admittedLeases.addAll(runAdmission.leases());
        c.governor.bindToRun(runId, admittedLeases);
        return null;
    }
}
