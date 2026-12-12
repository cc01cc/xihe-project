package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import org.springframework.http.HttpStatus;

final class ChatRunSubmissionFlow {
    private static final org.slf4j.Logger logger =
            org.slf4j.LoggerFactory.getLogger(ChatRunSubmissionFlow.class);
    final ChatRunSubmission q;
    private final ChatController c;
    ChatRunSubmissionFlow(ChatRunSubmission q) {
        this.q = q;
        this.c = q.c;
    }
    ResponseEntity<Map<String, Object>> authorizeTargets() {
        mergeMentionedAgentTargets();
        q.toRunOwner = null;
        if (!q.toParticipantIds.isEmpty()) {
            List<SessionParticipant> toTargetRows;
            try {
                toTargetRows = c.sessionParticipantService.authorizeToTargets(q.userId, q.workspaceId,
                        q.sessionId, q.toParticipantIds);
            } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
                return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
            }
            for (SessionParticipant toRow : toTargetRows) {
                if (c.support.isSelfParticipant(toRow, q.userId)) {
                    ChatController.logger.info("[LIFECYCLE] service=cp event=chat_self_target_rejected q.requestId={} "
                                    + "q.sessionId={} participantId={}",
                            c.diagnostics.currentRequestId(), q.sessionId, toRow.getId());
                    return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST,
                            "PARTICIPANT_SELF_TARGET",
                            "q.toParticipantIds must not contain the caller's own participant");
                }
            }
            q.toRunOwner = c.support.firstAgentTarget(toTargetRows);
            if (q.toRunOwner != null) {
                q.responderParticipantId = q.toRunOwner.getId().toString();
                try {
                    c.sessionParticipantService.authorizeAsParticipant(q.userId, q.workspaceId, q.sessionId,
                            q.responderParticipantId);
                } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
                    return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(),
                            e.getMessage());
                }
            }
        }
        return null;
    }
    private void mergeMentionedAgentTargets() {
        if (q.content == null || !q.content.contains("@")) {
            return;
        }
        List<MentionParser.RosterEntry> roster =
                c.support.mentionRoster(q.userId, q.workspaceId, q.sessionId);
        Set<UUID> agents = new HashSet<>();
        for (MentionParser.RosterEntry entry : roster) {
            if (SessionParticipant.KIND_AGENT.equals(entry.principalKind())
                    && entry.disabledAt() == null) {
                agents.add(entry.participantId());
            }
        }
        if (agents.isEmpty()) {
            return;
        }
        java.util.LinkedHashSet<UUID> targets = new java.util.LinkedHashSet<>(q.toParticipantIds);
        for (MentionParser.Mention mention : MentionParser.parse(q.content, roster).mentions()) {
            if (agents.contains(mention.participantId())) {
                targets.add(mention.participantId());
            }
        }
        q.toParticipantIds = new ArrayList<>(targets);
    }
    ResponseEntity<Map<String, Object>> acquire() {
        if (!c.lifecycle.acquireRun(q.sessionId, q.runId)) {
            c.governor.releaseRun(q.runId);
            ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_sse_rejected q.requestId={} q.sessionId={} q.runId={} errorCode=CHAT_IN_PROGRESS",
                    q.requestId, q.sessionId, q.runId);
            c.lifecycle.countRunRejected(q.runId, "CHAT_IN_PROGRESS");
            return ProblemDetailsHandler.problemResponse(HttpStatus.CONFLICT, "CHAT_IN_PROGRESS", "A chat run is already active for this q.session");
        }
        q.handedOff = false;
        return null;
    }
    ResponseEntity<Map<String, Object>> submit() {
            ChatSubmissionService.Submission submission = c.chatSubmissionService.create(
                    q.runId, q.sessionId, q.userId, q.workspaceId, q.branchId, q.idempotencyKey, q.requestHash,
                    q.provider, q.model, q.toolMode,
                    q.boundAtSubmissionAdmission ? q.frozenConnectionId : q.session.getProviderConnectionId(),
                    q.boundAtSubmissionAdmission ? q.frozenConnectionRevision : q.session.getConnectionRevision(),
                    c.lifecycle.instanceId(), q.requestId, q.content, q.attachmentsJson, q.attachmentIds,
                    q.responderParticipantId,
                    ChatDeliveryPayload.toJson(c.objectMapper, q.toParticipantIds, q.ccParticipantIds));
            q.chatRun = submission.run();
            if (!q.admission.isEmpty() && !q.admission.covers(q.chatRun.getProviderConnectionId(),
                    q.chatRun.getProvider(), q.chatRun.getModel())) {
                ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_admission_key_changed q.requestId={} q.sessionId={} q.runId={}"
                                + " addressKey={}/{}/{} runKey={}/{}/{} action=release_admission_and_reacquire",
                        q.requestId, q.sessionId, q.runId,
                        q.admission.connectionId(), q.admission.providerId(), q.admission.model(),
                        q.chatRun.getProviderConnectionId(), q.chatRun.getProvider(), q.chatRun.getModel());
                c.governor.releaseRun(q.runId);
                q.admission = com.cc01cc.p.xihe.cp.chat.ChatProviderLeasePort.Admission.none();
                c.governor.bindToRun(q.runId, q.runAdmission.leases());
            }
            q.userMessage = submission.userMessage();
            c.sessionParticipantService.replaceDefaultTo(
                    UUID.fromString(q.sessionId), q.toParticipantIds);
            if (!q.attachmentIds.isEmpty()) {
                ChatController.logger.debug("[LIFECYCLE] service=cp event=chat_attachments_linked q.runId={} count={}",
                        q.runId, q.attachmentIds.size());
            }
            ChatController.logger.info("[LIFECYCLE] service=cp event=chat_message_persisted q.requestId={} q.sessionId={} q.runId={} messageId={} attachments={}",
                    q.requestId, q.sessionId, q.runId, q.userMessage.getId(), q.attachmentIds.size());
            if (q.transportOnlyFailure) {
                c.chatSubmissionService.persistRunStatus(q.chatRun, "queued");
                boolean queued = c.requestQueue.enqueue(
                        q.sessionId, q.content, q.provider, q.model, q.toolMode, q.attachmentInfos,
                        q.userId, q.workspaceId, q.requestId, q.runId, q.perCallTimeouts.values());
                if (queued) {
                    c.governor.releaseRun(q.runId);
                    q.admission = com.cc01cc.p.xihe.cp.chat.ChatProviderLeasePort.Admission.none();
                c.activeRunRegistry.markHandedOff(q.sessionId, q.runId, java.time.Instant.now());
                    ChatController.logger.info("[LIFECYCLE] service=cp event=chat_run_queued q.requestId={} q.sessionId={} q.runId={} reason=agent_down",
                            q.requestId, q.sessionId, q.runId);
                    q.handedOff = true;
                    if (c.healthMonitor.isAgentUp()) {
                        c.lifecycle.drainQueuedRequests();
                    }
                    return ResponseEntity.accepted().body(c.support.runAcceptedBody(q.chatRun, "queued", q.sessionId,
                        q.userMessage.getId(), q.runId, "agent_down"));
                }
                c.chatSubmissionService.persistRunStatus(q.chatRun, "accepted");
            }
            if (q.explicitNoResponder) {
                c.chatRunLifecycleService.transition(q.runId, List.of("accepted"), "succeeded",
                        ChatController.SUPPRESSED_NO_RESPONDER, null, null, 0, 0, null);
                c.governor.releaseRun(q.runId);
                ChatController.logger.info("[LIFECYCLE] service=cp event=chat_primary_suppressed q.requestId={} q.sessionId={} "
                                + "q.runId={} cause=explicit_empty_to",
                        q.requestId, q.sessionId, q.runId);
                q.handedOff = true;
                Map<String, Object> suppressedBody = c.support.runAcceptedBody(q.chatRun, "succeeded", q.sessionId,
                        q.userMessage.getId(), q.runId, "primary_suppressed");
                suppressedBody.put("terminalOutcome", ChatController.SUPPRESSED_NO_RESPONDER);
                return ResponseEntity.accepted().body(suppressedBody);
            }
        return null;
    }
    ResponseEntity<Map<String, Object>> dispatch() {
            List<MentionParser.RosterEntry> roster = c.support.mentionRoster(q.userId, q.workspaceId, q.sessionId);
            MentionParser.ParseResult mentions = MentionParser.parse(q.content, roster);
            c.chatSubmissionService.patchUnresolvedDelivery(q.userMessage, mentions.unresolvedTokens());
            Set<UUID> toTargetIds = q.toParticipantIds.isEmpty() ? new HashSet<>() : new HashSet<>(q.toParticipantIds);
            List<UUID> extraResponders = new ArrayList<>();
            if (q.toParticipantIds.isEmpty() && q.responders != null && q.responders.size() > 1) {
                for (int i = 1; i < q.responders.size(); i++) {
                    extraResponders.add(q.responders.get(i).participantId());
                }
                toTargetIds.addAll(extraResponders);
            }
            // suppression but keep the notifications the sender asked for: the
            if (!q.toParticipantIds.isEmpty() && q.toRunOwner == null) {
                WakeFanOutService.WakeHandoff ccHandoff = c.wakeFanOutService.fanOut(
                        UUID.fromString(q.sessionId), q.workspaceId, q.userId, q.runId, q.content, roster,
                        q.ccParticipantIds, toTargetIds);
                if (!ccHandoff.enqueued()) {
                    ChatController.logger.error("[LIFECYCLE] service=cp event=wake_handoff_lost q.requestId={} q.sessionId={} "
                                    + "q.runId={} cause=explicit_to_human_only skipReason={}", q.requestId,
                            q.sessionId, q.runId, ccHandoff.skipReason());
                }
                WakeFanOutService.TargetedWake humanWake = c.wakeFanOutService.targetedFanOut(
                        UUID.fromString(q.sessionId), q.workspaceId, q.userId, q.runId, q.content,
                        q.toParticipantIds);
                c.chatRunLifecycleService.transition(q.runId, List.of("accepted"), "succeeded",
                        ChatController.SUPPRESSED_NO_RESPONDER, null, null, 0, 0, null);
                c.governor.releaseRun(q.runId);
                ChatController.logger.info("[LIFECYCLE] service=cp event=chat_primary_suppressed q.requestId={} "
                                + "q.sessionId={} q.runId={} cause=explicit_to_human_only targets={}",
                        q.requestId, q.sessionId, q.runId, q.toParticipantIds.size());
                q.handedOff = true;
                Map<String, Object> humanOnlyBody = c.support.runAcceptedBody(q.chatRun, "succeeded", q.sessionId,
                        q.userMessage.getId(), q.runId, "primary_suppressed");
                humanOnlyBody.put("terminalOutcome", ChatController.SUPPRESSED_NO_RESPONDER);
                c.support.putTargetBuckets(humanOnlyBody, humanWake, new ArrayList<>(),
                        q.toParticipantIds.size(), q.sessionId, q.runId);
                return ResponseEntity.accepted().body(humanOnlyBody);
            }
            final com.cc01cc.p.xihe.cp.chat.ChatProviderLeasePort.Admission dispatchAdmission =
                    q.admission == null
                            ? com.cc01cc.p.xihe.cp.chat.ChatProviderLeasePort.Admission.none()
                            : q.admission;
            c.execution.execAsync(q.sessionId, q.content, q.provider, q.model, q.toolMode, q.perCallTimeouts.values(),
                    q.attachmentInfos, q.userId, q.workspaceId, q.requestId, q.runId, dispatchAdmission, null, q.responder);
            c.wakeFanOutService.fanOut(UUID.fromString(q.sessionId), q.workspaceId, q.userId, q.runId,
                    q.content, roster, q.ccParticipantIds, toTargetIds);
            WakeFanOutService.TargetedWake extraWake = extraResponders.isEmpty() ? null
                    : c.wakeFanOutService.targetedFanOut(UUID.fromString(q.sessionId), q.workspaceId,
                            q.userId, q.runId, q.content, extraResponders);
            if (extraWake != null && !extraWake.failedTargets().isEmpty()) {
                ChatController.logger.warn("[LIFECYCLE] service=cp event=responder_fanout_partial "
                                + "q.requestId={} q.sessionId={} q.runId={} failed={}",
                        q.requestId, q.sessionId, q.runId, extraWake.failedTargets());
            }
            q.handedOff = true;
            Map<String, Object> acceptedBody = c.support.runAcceptedBody(q.chatRun, "accepted", q.sessionId,
                    q.userMessage.getId(), q.runId, null);
            if (!q.toParticipantIds.isEmpty()) {
                List<String> runIds = new ArrayList<>();
                runIds.add(q.runId);
                List<UUID> remainingTargets = new ArrayList<>(q.toParticipantIds);
                remainingTargets.remove(q.toRunOwner.getId());
                WakeFanOutService.TargetedWake targeted = remainingTargets.isEmpty() ? null
                        : c.wakeFanOutService.targetedFanOut(UUID.fromString(q.sessionId), q.workspaceId,
                                q.userId, q.runId, q.content, remainingTargets);
                c.support.putTargetBuckets(acceptedBody, targeted, runIds, q.toParticipantIds.size(),
                        q.sessionId, q.runId);
            } else if (extraWake != null) {
                List<String> runIds = new ArrayList<>();
                runIds.add(q.runId);
                c.support.putTargetBuckets(acceptedBody, extraWake, runIds,
                        extraResponders.size() + 1, q.sessionId, q.runId);
            }
            return ResponseEntity.accepted().body(acceptedBody);
    }
}
