package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Split out of ChatController (task-1265); reaches the controller through {@code c}. */
class ChatRunQueries {
    private final ChatController c;

    ChatRunQueries(ChatController c) {
        this.c = c;
    }

    public ResponseEntity<FollowUpQueueSnapshot> withdrawFollowUp(
            @PathVariable String sessionId, @PathVariable UUID itemId) {
        return ResponseEntity.ok(c.followUpQueueService.withdraw(
                sessionId, TenantContext.getUserId(), TenantContext.getWorkspaceId(), itemId));
    }

    public ResponseEntity<FollowUpQueueSnapshot> continueFollowUpQueue(@PathVariable String sessionId) {
        FollowUpQueueService.ContinueResult result = c.followUpQueueService.continueQueue(
                sessionId, TenantContext.getUserId(), TenantContext.getWorkspaceId());
        return ResponseEntity.status(result.changed() ? HttpStatus.ACCEPTED : HttpStatus.OK)
                .body(result.snapshot());
    }

    public SseEmitter events(@RequestParam(name = "sessionId") String sessionId,
                             @RequestParam(name = "asParticipantId", required = false) String asParticipantId,
                             @RequestHeader(name = "X-XH-SSE-Connection-Id", required = false)
                             String connectionId,
                             @RequestHeader(name = "X-Workspace-Id", required = false) String workspaceHeader) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new com.cc01cc.p.xihe.cp.config.CpApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "sessionId is required");
        }
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null) {
            throw CpApiException.workspaceContextRequired();
        }
        // PLAN-0647 D-678/D-47-05: a request WITHOUT the header is the workspace-less intent; it must
        // resolve an owner-only, workspace-less Session (a workspace Session answers 400 WORKSPACE_
        // CONTEXT_REQUIRED instead of being adopted by the interceptor/token fallback). Requests
        // WITH the header keep the byte-identical workspace path.
        if (workspaceHeader == null) {
            // Header-less: the ROW decides (D-47-05). A NULL workspace is the pure-chat scope; a
            // workspace Session keeps its workspace from the token claim (the pre-D-678 behaviour).
            Session rowProbe = c.sessionService.requireOwnedSession(sessionId, userId);
            if (rowProbe.getWorkspaceId() == null) {
                workspaceId = null;
            } else if (workspaceId == null) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "WORKSPACE_CONTEXT_REQUIRED",
                        "This Session belongs to a workspace; send X-Workspace-Id");
            } else {
                c.sessionService.requireCurrent(sessionId, userId, workspaceId);
            }
        } else {
            c.sessionService.requireCurrent(sessionId, userId, workspaceId);
        }
        // PLAN-0623 M1b-③ / D23-08: a declared participant view must be one the caller is
        // authorised to act for — same gate as chat --as; undeclared = observer (full stream).
        String declaredView = asParticipantId == null || asParticipantId.isBlank() ? null : asParticipantId;
        if (declaredView != null) {
            // D-1438 (task-48): a workspace-less session supports a declared participant view too.
            // The gate is the participant gate (D23-08), not a workspace context — it answers 403
            // PARTICIPANT_CAP_DENIED on its own when the caller may not speak as that row.
            c.sessionParticipantService.authorizeAsParticipant(userId, workspaceId, sessionId, declaredView);
        }
        SseEmitter emitter = c.sseManager.createEmitter(sessionId, declaredView, connectionId);
        c.sseManager.send(sessionId, "connected", Map.of("sessionId", sessionId, "type", "connected"));
        if (workspaceId != null) {
            // Approvals are workspace-scoped (approval_requests.workspace_id NOT NULL); a pure-chat
            // session can never own one, so the replay is skipped rather than passed a null tenant.
            for (Map<String, Object> approval : c.approvalService.replayPending(sessionId, userId, workspaceId)) {
                c.sseManager.send(sessionId, "approval_request", approval);
            }
        }
        ChatController.logger.info("[LIFECYCLE] service=cp event=chat_sse_connected requestId={} sessionId={} workspaceId={} connectionGeneration={} outcome=ok",
                c.diagnostics.currentRequestId(), sessionId, workspaceId, c.sseManager.connectionGeneration(sessionId));
        return emitter;
    }

    public ResponseEntity<Map<String, Object>> getRunStatus(@PathVariable String runId) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || workspaceId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        UUID runUuid;
        try {
            runUuid = UUID.fromString(runId);
        } catch (IllegalArgumentException e) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.NOT_FOUND, "RUN_NOT_FOUND", "Chat run not found");
        }
        try {
            return ResponseEntity.ok(c.chatRunReadService.getStatus(runUuid, runId, userId, workspaceId));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    public ResponseEntity<Map<String, Object>> getRunAttempts(@PathVariable String runId) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || workspaceId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        UUID runUuid;
        try {
            runUuid = UUID.fromString(runId);
        } catch (IllegalArgumentException e) {
            return ProblemDetailsHandler.problemResponse(HttpStatus.NOT_FOUND, "RUN_NOT_FOUND", "Chat run not found");
        }
        try {
            return ResponseEntity.ok(c.chatRunReadService.getRunAttempts(runUuid, runId, userId, workspaceId));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    public ResponseEntity<Map<String, Object>> listSessionRuns(
            @PathVariable String sessionId,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "100") int size) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || workspaceId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        // BL-299: the run list is read-only metadata (runId/status/origin/terminal outcome/error
        // code/timestamps/waiting links). The messages read surface already exposes the same run
        // fields to an invited participant; there is no owner-only content here.
        Session session = c.sessionService.requireReadable(sessionId, userId, workspaceId);
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), 200);
        return ResponseEntity.ok(c.chatRunReadService.listSessionRuns(
                session.getId().toString(), safePage, safeSize));
    }

    public ResponseEntity<Map<String, Object>> getSessionDispatchQueue(@PathVariable String sessionId) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || workspaceId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        Session session = c.sessionService.requireReadable(sessionId, userId, workspaceId);
        List<Map<String, Object>> entries = c.dispatchQueueService.queueView(session.getId().toString());
        // 队列为空也返回 200 + 空数组：调用方据此把「排队中」标记撤掉，而不是靠 404 推断。
        return ResponseEntity.ok(Map.of("queue", entries, "sessionId", session.getId().toString()));
    }

    public ResponseEntity<Map<String, Object>> getSessionMonitor(@PathVariable String sessionId) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || workspaceId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }
        try {
            Session session = c.sessionService.requireCurrent(sessionId, userId, workspaceId);
            return ResponseEntity.ok(c.sessionMonitorService.getMonitor(session, userId, workspaceId));
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
    }

    public ResponseEntity<Map<String, Object>> cancelRun(
            @PathVariable String runId,
            @RequestBody(required = false) Map<String, Object> request) {
        String userId = TenantContext.getUserId();
        String workspaceId = TenantContext.getWorkspaceId();
        if (userId == null || workspaceId == null) {
            return ProblemDetailsHandler.workspaceContextRequired();
        }

        String reason = request != null ? (String) request.getOrDefault("reason", "user_requested") : "user_requested";
        // PLAN-0407 T2.5：序列化认领（条件更新，与 spawn 的 parent Run 行锁同一行）
        // → 认领获胜者收口根 run → 沿 kind=spawn 停止传播 + 有界等待。
        ChatRunCancellationService.CancelClaim claim;
        try {
            claim = c.chatRunCancellationService.cancelForCurrentOwner(runId, userId, workspaceId, reason);
        } catch (CpApiException e) {
            return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
        }
        return switch (claim.outcome()) {
            case CLAIMED, ALREADY_CANCELLING ->
                    ResponseEntity.ok(Map.of("status", "cancel_accepted", "runId", runId));
            case NOT_CANCELLABLE ->
                    ProblemDetailsHandler.problemResponse(HttpStatus.CONFLICT, "RUN_NOT_CANCELLABLE",
                            "Run is in terminal state: " + claim.status());
            case NOT_FOUND ->
                    ProblemDetailsHandler.problemResponse(HttpStatus.NOT_FOUND, "RUN_NOT_FOUND", "Chat run not found");
        };
    }


    void onFollowUpQueueWakeup(FollowUpQueueWakeupEvent event) {
        String queueReservationKey = ChatController.FOLLOW_UP_QUEUE_RESERVATION_PREFIX + event.sessionId();
        String reservationId = UUID.randomUUID().toString();
        if (!c.activeRunRegistry.tryReserve(queueReservationKey, reservationId)) {
            return;
        }
        boolean retryAdmission = false;
        try {
            c.followUpQueueService.admitHead(event.sessionId(), admission -> {
                com.cc01cc.p.xihe.cp.chat.entity.Session session = admission.session();
                com.cc01cc.p.xihe.cp.chat.entity.SessionFollowUpItem item = admission.item();
                Map<String, Integer> timeouts = c.objectMapper.convertValue(item.getToolTimeouts(),
                        new tools.jackson.core.type.TypeReference<
                                java.util.LinkedHashMap<String, Integer>>() {});
                String provider = session.getProviderConnectionId() == null
                        ? item.getProvider() : session.getModelProvider();
                String model = session.getProviderConnectionId() == null
                        ? item.getModel() : session.getModelName();
                UUID followUpPrincipal =
                        c.sessionParticipantService.responderPrincipalIdFor(session.getId(), null);
                String principalId = followUpPrincipal == null ? null : followUpPrincipal.toString();
                String responderParticipantId = followUpPrincipal == null ? null
                        : c.sessionParticipantService.participantIdForPrincipal(
                                session.getId(), followUpPrincipal).map(UUID::toString).orElse(null);
                String branchId = item.getBranchId().toString();
                String requestHash = ChatRequestHash.calculate(c.objectMapper, item.getContent(), provider, model,
                        item.getToolMode(), admission.attachments().fileIds(), timeouts, principalId, branchId);
                java.util.List<Map<String, Object>> attachmentRefs = new java.util.ArrayList<>();
                for (com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo attachment : admission.attachments().references()) {
                    Map<String, Object> ref = new java.util.LinkedHashMap<>();
                    ref.put("fileId", attachment.getId());
                    ref.put("name", attachment.getName());
                    ref.put("type", attachment.getType());
                    ref.put("size", attachment.getSize());
                    attachmentRefs.add(ref);
                }
                String attachmentsJson;
                try {
                    attachmentsJson = c.objectMapper.writeValueAsString(attachmentRefs);
                } catch (Exception e) {
                    throw new IllegalStateException("Unable to serialize admitted Follow-up attachments", e);
                }
                String runId = UUID.randomUUID().toString();
                ChatSubmissionService.Submission created = c.chatSubmissionService.createFollowUp(
                        runId, event.sessionId(), session.getUserId(), session.getWorkspaceId(), branchId,
                        item.getIdempotencyKey(), requestHash, provider, model, item.getToolMode(),
                        session.getProviderConnectionId(), session.getConnectionRevision(), c.lifecycle.instanceId(),
                        UUID.randomUUID().toString(), item.getContent(), attachmentsJson,
                        admission.attachments().fileIds(), responderParticipantId);
                return new FollowUpQueueService.ChildAdmission(
                        created.run().getId(), created.userMessage().getId());
            });
        } catch (Exception e) {
            ChatController.logger.error("[LIFECYCLE] service=cp event=follow_up_queue_dispatch_failed "
                            + "sessionId={} retryAttempt={} failureType={}",
                    event.sessionId(), event.retryAttempt(), e.getClass().getSimpleName(), e);
            retryAdmission = true;
        } finally {
            c.activeRunRegistry.releaseReservation(queueReservationKey, reservationId);
        }
        if (retryAdmission) {
            c.followUpQueueService.scheduleAdmissionRetry(event);
        }
    }
}
