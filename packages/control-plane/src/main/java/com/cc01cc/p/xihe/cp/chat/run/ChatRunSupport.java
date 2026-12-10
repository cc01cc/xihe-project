package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Split out of ChatController (task-1265); reaches the controller through {@code c}. */
class ChatRunSupport {
    private final ChatController c;

    ChatRunSupport(ChatController c) {
        this.c = c;
    }

    static boolean isSelfParticipant(SessionParticipant row, String userId) {
        return row != null && isSelfPrincipal(row.getPrincipalId(), userId);
    }

    static boolean isSelfPrincipal(java.util.UUID principalId, String userId) {
        return principalId != null && userId != null
                && userId.equalsIgnoreCase(principalId.toString());
    }

    /**
     * task-1512/task-1528: does this Session have an eligible <b>agent</b> recipient? The roster
     * always holds the human owner since task-1528, so "any participant" is no longer the right
     * question — answer 400 {@code NO_RECIPIENT} only when no enabled AGENT participant can answer,
     * before {@code admissionSnapshot} / model resolution, so an agent-less session is never
     * reported as a binding failure. A roster read failure is fail-open: a DB fault must not be
     * re-labelled as "no recipient".
     */
    boolean hasAgentRecipient(String userId, String workspaceId, String sessionId) {
        try {
            return c.sessionParticipantService.list(userId, workspaceId, sessionId)
                    .participants().stream()
                    .anyMatch(view -> SessionParticipant.KIND_AGENT.equals(view.principalKind())
                            && view.disabledAt() == null);
        } catch (RuntimeException unreadable) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=participant_roster_unavailable "
                            + "sessionId={} requestId={} reason={}", sessionId, requestIdOrNull(),
                    unreadable.getClass().getSimpleName());
            return true;
        }
    }

    boolean hasHumanOnlyTargetSelection(String sessionId, List<UUID> targetParticipantIds) {
        if (targetParticipantIds == null || targetParticipantIds.isEmpty()) {
            return false;
        }
        UUID sessionUuid = UUID.fromString(sessionId);
        for (UUID participantId : targetParticipantIds) {
            try {
                SessionParticipantService.Responder target =
                        c.sessionParticipantService.responderFor(sessionUuid, participantId.toString());
                if (target == null || !SessionParticipant.KIND_HUMAN.equals(target.principalKind())) {
                    return false;
                }
            } catch (RuntimeException unresolvedTarget) {
                return false;
            }
        }
        return true;
    }

    /**
     * task-2197: a Run's answering identity is exactly its TO target. The former
     * {@code respond_policy} scan and the single-role fallback are gone — a Session's default TO
     * set is the only non-explicit source of multiple responders, and it is resolved by
     * {@code SessionDefaultToService} before this point.
     */
    List<SessionParticipantService.Responder> respondersFor(String sessionId,
                                                           String responderParticipantId) {
        if (responderParticipantId == null || responderParticipantId.isBlank()) {
            return List.of();
        }
        SessionParticipantService.Responder explicit =
                c.sessionParticipantService.responderFor(UUID.fromString(sessionId),
                        responderParticipantId);
        return explicit == null ? List.of() : List.of(explicit);
    }

    List<MentionParser.RosterEntry> mentionRoster(String userId, String workspaceId,
                                                          String sessionId) {
        try {
            List<MentionParser.RosterEntry> entries = new ArrayList<>();
            for (com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService.ParticipantView view
                    : c.sessionParticipantService.list(userId, workspaceId, sessionId).participants()) {
                if (isSelfPrincipal(view.principalId(), userId)) {
                    // Observable, not silent: the cc path can only report "not_in_roster" for this id,
                    // so the reason it was dropped has to be stated where it is dropped.
                    ChatController.logger.info("[LIFECYCLE] service=cp event=mention_roster_self_excluded requestId={} "
                                    + "sessionId={} participantId={}", requestIdOrNull(), sessionId,
                            view.participantId());
                    continue;
                }
                entries.add(new MentionParser.RosterEntry(view.participantId(), view.principalKind(),
                        view.displayName(), view.role(), view.respondPolicy(), view.disabledAt()));
            }
            return entries;
        } catch (RuntimeException noRoster) {
            // BL-273: a roster failure must be VISIBLE — silently returning an empty roster degrades a
            // DB/permission fault into "@mention suppression quietly stopped working" with no alert.
            // The dispatch still proceeds (chat must not die because the roster is unreadable), but the
            // warn line is greppable: event=mention_roster_unavailable.
            ChatController.logger.warn("[LIFECYCLE] service=cp event=mention_roster_unavailable sessionId={} "
                            + "requestId={} reason={}", sessionId, requestIdOrNull(),
                    noRoster.getClass().getSimpleName());
            return List.of();
        }
    }

    static String requestIdOrNull() {
        return org.slf4j.MDC.get(com.cc01cc.p.xihe.cp.logging.RequestIdFilter.MDC_KEY);
    }

    void attachPathMentions(Map<String, Object> agentRequest, String sessionId,
                                    String userId, String workspaceId, String content) {
        if (content == null || !content.contains("@")) {
            return;
        }
        List<MentionParser.RosterEntry> roster = mentionRoster(userId, workspaceId, sessionId);
        com.cc01cc.p.xihe.cp.context.service.MentionPathResolver.Resolution resolution =
                c.mentionPathResolver.resolve(sessionId, userId, workspaceId, content,
                        token -> !MentionParser.parse("@" + token, roster).mentions().isEmpty());
        // Defensive: unit tests build this controller with a bare mock (resolve → null).
        if (resolution == null || resolution.entries().isEmpty()) {
            return;
        }
        List<Map<String, Object>> payload = new ArrayList<>();
        for (com.cc01cc.p.xihe.cp.context.service.MentionPathResolver.Entry entry
                : resolution.entries()) {
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("path", entry.path());
            item.put("kind", entry.kind());
            item.put("content", entry.content());
            item.put("truncated", entry.truncated());
            payload.add(item);
        }
        agentRequest.put("pathMentions", payload);
    }

    List<com.cc01cc.p.xihe.cp.files.dto.AttachmentInfo> resolveAdmittedAttachments(String attachmentsJson)
            throws java.io.IOException {
        return c.chatAttachmentService.resolveAdmittedMessageAttachments(attachmentsJson);
    }

    List<String> extractAttachmentIds(Map<String, Object> request) {
        Object raw = request.get("attachments");
        if (raw == null) {
            return List.of();
        }
        if (raw instanceof List<?> list) {
            return list.stream()
                    .map(Object::toString)
                    .filter(s -> s != null && !s.isBlank())
                    .toList();
        }
        return List.of();
    }

    String requestHash(String content, String provider, String model,
                               String toolMode, List<String> attachmentIds,
                               Map<String, Integer> toolTimeouts, String agentPrincipalId, String branchId) {
        return ChatRequestHash.calculate(c.objectMapper, content, provider, model,
                toolMode, attachmentIds, toolTimeouts, agentPrincipalId, branchId);
    }

    String requestHash(String content, String provider, String model,
                               String toolMode, List<String> attachmentIds,
                               Map<String, Integer> toolTimeouts, String agentPrincipalId, String branchId,
                               List<String> toParticipantIds) {
        return ChatRequestHash.calculate(c.objectMapper, content, provider, model,
                toolMode, attachmentIds, toolTimeouts, agentPrincipalId, branchId,
                toParticipantIds);
    }

    static Map<String, String> targetEntry(WakeFanOutService.TargetedFailure target) {
        Map<String, String> entry = new LinkedHashMap<>(4);
        entry.put("participantId", target.participantId());
        entry.put("reason", target.reason());
        if (target.detail() != null) {
            entry.put("detail", target.detail());
        }
        return entry;
    }

    static SessionParticipant firstAgentTarget(List<SessionParticipant> targets) {
        for (SessionParticipant row : targets) {
            if (SessionParticipant.KIND_AGENT.equals(row.getPrincipalKind())) {
                return row;
            }
        }
        return null;
    }

    void putTargetBuckets(Map<String, Object> body, WakeFanOutService.TargetedWake targeted,
                                  List<String> runIds, int requestedTargets, String sessionId,
                                  String runId) {
        List<Map<String, String>> failedTargets = new ArrayList<>();
        List<Map<String, String>> deferredTargets = new ArrayList<>();
        List<Map<String, String>> notifiedTargets = new ArrayList<>();
        List<Map<String, String>> suppressedTargets = new ArrayList<>();
        if (targeted != null) {
            targeted.runIds().forEach(id -> runIds.add(id.toString()));
            targeted.failedTargets().forEach(failure -> failedTargets.add(targetEntry(failure)));
            targeted.deferredTargets().forEach(deferred -> deferredTargets.add(targetEntry(deferred)));
            targeted.notifiedTargets().forEach(notified -> notifiedTargets.add(targetEntry(notified)));
            targeted.suppressedTargets()
                    .forEach(suppressed -> suppressedTargets.add(targetEntry(suppressed)));
        }
        body.put("runIds", runIds);

        // BL-283 (Lead ruling 2026-11-05) + task-53 + task-60: FIVE explicit buckets, one
        // invariant — runIds + failed + deferred + notified + suppressed = requested targets.
        // Deferred = queued (a follow-up item waits for a slot); notified = a HUMAN target
        // whose delivery IS the notification (outcome=notify, no run); suppressed = the
        // target was deliberately not woken (muted config / judge declined / policy refused)
        // with nothing gone wrong; failed = a real dispatch error. None is ever silent, and
        // only failed logs at ERROR.
        if (!deferredTargets.isEmpty()) {
            body.put("deferredTargets", deferredTargets);
            ChatController.logger.info("[LIFECYCLE] service=cp event=to_fanout_deferred sessionId={} runId={} "
                            + "targets={} dispatched={} deferred={} failed={}", sessionId, runId,
                    requestedTargets, runIds.size(), deferredTargets.size(),
                    failedTargets.size());
        }
        if (!notifiedTargets.isEmpty()) {
            body.put("notifiedTargets", notifiedTargets);
            ChatController.logger.info("[LIFECYCLE] service=cp event=to_fanout_notified sessionId={} runId={} "
                            + "targets={} dispatched={} deferred={} failed={} notified={} "
                            + "suppressed={}", sessionId, runId, requestedTargets,
                    runIds.size(), deferredTargets.size(), failedTargets.size(),
                    notifiedTargets.size(), suppressedTargets.size());
        }
        if (!suppressedTargets.isEmpty()) {
            // task-60: INFO, not ERROR — a muted / judge-declined / policy-refused target is
            // not a malfunction. The detail token says which of the three it was.
            body.put("suppressedTargets", suppressedTargets);
            ChatController.logger.info("[LIFECYCLE] service=cp event=to_fanout_suppressed sessionId={} "
                            + "runId={} targets={} dispatched={} deferred={} failed={} "
                            + "notified={} suppressed={}", sessionId, runId,
                    requestedTargets, runIds.size(), deferredTargets.size(),
                    failedTargets.size(), notifiedTargets.size(), suppressedTargets.size());
        }
        if (!failedTargets.isEmpty()) {
            body.put("failedTargets", failedTargets);
            ChatController.logger.error("[LIFECYCLE] service=cp event=to_fanout_partial sessionId={} runId={} "
                            + "targets={} dispatched={} deferred={} failed={} notified={} "
                            + "suppressed={}", sessionId, runId, requestedTargets,
                    runIds.size(), deferredTargets.size(), failedTargets.size(),
                    notifiedTargets.size(), suppressedTargets.size());
        }
        if (runIds.size() + failedTargets.size() + deferredTargets.size()
                + notifiedTargets.size() + suppressedTargets.size()
                != requestedTargets) {
            ChatController.logger.error("[LIFECYCLE] service=cp event=to_fanout_accounting_mismatch sessionId={} "
                            + "runId={} targets={} dispatched={} deferred={} failed={} notified={} "
                            + "suppressed={}", sessionId, runId, requestedTargets,
                    runIds.size(), deferredTargets.size(), failedTargets.size(),
                    notifiedTargets.size(), suppressedTargets.size());
        }
    }

    static Map<String, Object> runAcceptedBody(ChatRun run, String status, String sessionId,
                                                       java.util.UUID messageId, String runId, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status);
        body.put("origin", run.getOrigin());
        body.put("sessionId", sessionId);
        body.put("messageId", messageId);
        body.put("runId", runId);
        if (reason != null) {
            body.put("reason", reason);
        }
        body.put("agentPrincipalId", run.getAgentPrincipalId() == null
                ? null : run.getAgentPrincipalId().toString());
        return body;
    }

    Map<String, Object> runResponse(ChatSubmissionService.SubmissionReplay run) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", run.status());
        response.put("origin", run.origin());
        response.put("sessionId", run.sessionId());
        response.put("runId", run.runId());
        response.put("providerConnectionId", run.providerConnectionId());
        response.put("connectionRevision", run.connectionRevision());
        if (run.messageId() != null) {
            response.put("messageId", run.messageId());
        }
        if (run.terminalOutcome() != null) {
            response.put("outcome", run.terminalOutcome());
        }
        if (run.errorCode() != null) {
            response.put("errorCode", run.errorCode());
        }
        return response;
    }
}
