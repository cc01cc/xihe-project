package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.service.SessionParticipantService;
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

    String primaryParticipantId(String userId, String workspaceId, String sessionId) {
        try {
            SessionParticipantService.Responder primary =
                    c.sessionParticipantService.responderFor(UUID.fromString(sessionId), null);
            return primary == null ? null : primary.participantId().toString();
        } catch (RuntimeException noPrimary) {
            return null;
        }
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
     * task-1365：默认 TO 可以多选。显式 {@code as} 仍然只解析那一个（旧客户端/点选「对谁说」的
     * 语义不变）；没有 {@code as} 时按每个成员自己的 {@code respond_policy} 求值：
     * ALWAYS 全响应，WHEN_MENTIONED/JUDGE 仅在本消息 @ 到时响应，MUTED 永不响应。
     *
     * <p>空列表表示没有按策略命中的回答者；task-1673 之后“TO 字段省略”由调用方直接走
     * message-only，不依赖本方法。显式 TO=[] 仍保留 D-1273 的 suppress 路径。</p>
     */
    List<SessionParticipantService.Responder> respondersFor(String userId, String workspaceId,
                                                           String sessionId, String content,
                                                           String asParticipantId) {
        UUID sessionUuid = UUID.fromString(sessionId);
        if (asParticipantId != null && !asParticipantId.isBlank()) {
            SessionParticipantService.Responder explicit =
                    c.sessionParticipantService.responderFor(sessionUuid, asParticipantId);
            return explicit == null ? List.of() : List.of(explicit);
        }
        List<MentionParser.RosterEntry> roster = mentionRoster(userId, workspaceId, sessionId);
        java.util.Set<UUID> mentioned = new java.util.HashSet<>();
        for (MentionParser.Mention mention : MentionParser.parse(
                content == null ? "" : content, roster).mentions()) {
            mentioned.add(mention.participantId());
        }
        List<SessionParticipantService.Responder> responders = new ArrayList<>();
        try {
            for (SessionParticipantService.ParticipantView view
                    : c.sessionParticipantService.list(userId, workspaceId, sessionId).participants()) {
                if (!SessionParticipant.KIND_AGENT.equals(view.principalKind())
                        || view.disabledAt() != null) {
                    continue;
                }
                String policy = view.respondPolicy();
                if (SessionParticipant.RESPOND_MUTED.equals(policy)) {
                    continue;
                }
                boolean responds = SessionParticipant.RESPOND_ALWAYS.equals(policy)
                        || ((SessionParticipant.RESPOND_WHEN_MENTIONED.equals(policy)
                                || SessionParticipant.RESPOND_JUDGE.equals(policy))
                                && mentioned.contains(view.participantId()));
                if (responds) {
                    responders.add(new SessionParticipantService.Responder(
                            view.participantId(), view.principalKind(), view.principalId()));
                }
            }
        } catch (RuntimeException noRoster) {
            ChatController.logger.warn("[LIFECYCLE] service=cp event=responder_roster_unavailable "
                            + "sessionId={} requestId={} reason={}", sessionId, requestIdOrNull(),
                    noRoster.getClass().getSimpleName());
            responders.clear();
        }
        if (responders.isEmpty()) {
            SessionParticipantService.Responder legacy =
                    c.sessionParticipantService.responderFor(sessionUuid, null);
            return legacy == null ? List.of() : List.of(legacy);
        }
        // 旧语义里 PRIMARY 是缺省回答者：多回答者时仍让它排在第一位，run 归属不变。
        String primaryId = primaryParticipantId(userId, workspaceId, sessionId);
        if (primaryId != null) {
            for (int i = 0; i < responders.size(); i++) {
                if (primaryId.equalsIgnoreCase(responders.get(i).participantId().toString())) {
                    if (i > 0) {
                        responders.add(0, responders.remove(i));
                    }
                    break;
                }
            }
        }
        return List.copyOf(responders);
    }

    List<MentionParser.RosterEntry> mentionRoster(String userId, String workspaceId,
                                                          String sessionId) {
        try {
            List<MentionParser.RosterEntry> entries = new ArrayList<>();
            for (com.cc01cc.p.xihe.cp.service.SessionParticipantService.ParticipantView view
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
                               List<String> toParticipantIds, String asParticipantId) {
        return ChatRequestHash.calculate(c.objectMapper, content, provider, model,
                toolMode, attachmentIds, toolTimeouts, agentPrincipalId, branchId,
                toParticipantIds, asParticipantId);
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
