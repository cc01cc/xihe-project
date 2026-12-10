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

/** task-1265: authorization + submission phases for {@code POST /api/v1/chat}. */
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
        // PLAN-0665 M1/Q3 + task-65: every explicit TO target is authorized for DELIVERY (roster
        // membership + enabled), never as a speak-as bypass — a selector must not become an
        // impersonation door.
        q.toRunOwner = null;
        if (!q.toParticipantIds.isEmpty()) {
            List<SessionParticipant> toTargetRows;
            try {
                toTargetRows = c.sessionParticipantService.authorizeToTargets(q.userId, q.workspaceId,
                        q.sessionId, q.toParticipantIds);
            } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
                return ProblemDetailsHandler.problemResponse(e.getStatus(), e.getCode(), e.getMessage());
            }
            // task-104 (source: cp-1 task-100 review ① + task-103 roster reading): "deliver to
            // yourself" is not a delivery. The delivery gate above checks roster membership and
            // enabled-ness only, and the roster does NOT filter the caller out (task-103 §A: the CP
            // returns every row of the session), so a client — the UI today, any direct API client
            // tomorrow — could name its own participant row as a TO target. What that produces is not
            // a notification anyone needs: the message is already in the conversation the caller is
            // reading, and when it is the ONLY target the run reaches the human-only suppression
            // below (202 + suppressed_no_responder = "accepted, nobody will ever answer"). Refusing
            // loudly is the product answer; silently dropping the target would hide the caller's
            // intent instead (D-1273/§5b: a failed pre-check refuses the whole request).
            //
            // The rule is stated over the CALLER's identity, never over "as ∈ TO". An AGENT target
            // equal to `as` is the NORMAL shape — task-87 derives `as` from the first AGENT target and
            // every fan-out run belongs to a target — so a blanket "as must not be a target" rule
            // would break TO=[agent] and TO=[agent, agent] (pinned by
            // chat_twoTargets_carriesNotifiedBucketIn202Body). A caller's own row can only be a HUMAN
            // one: AGENT rows carry agent principal ids, which never equal a user id.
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
            // task-87 (from task-80 §B): the submission Run belongs to a target that can ANSWER —
            // the first AGENT in request order — not blindly to TO[0]. task-1864 removed the
            // caller-supplied speaker, so this is the only attribution source left.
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
        // PLAN-0623 M1b-②: cap 与 run 归属必须出自同一个 Responder —— 在请求线程解析一次并随
        // execAsync 链传到 lease 段；lease 段不得重新解析（否则"A 的 cap"可能驱动"B 的消息"）。
        // 解析必须无条件：responderFor(sessionId, null) 落默认 TO 成员行（缺省回答者）；
        // 只在显式 as 时解析会让缺省 run 的 SSE 归属丢失（真栈 A/B 联验抓到）。
        // responder == null（会话既无默认 TO 也无显式 as）时 lease 段走 0622 C3 冻结语义（D23-31 双轨）。
        return null;
    }

    /**
     * task-2197: an {@code @Agent} token is a TO target. Human mentions keep their existing
     * notify-only meaning (the UI puts them in CC); agent mentions are unioned into the effective
     * TO set before authorization so the same send cannot create a policy run and a mention run for
     * one participant.
     */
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
            // PLAN-0645: only a duplicate dispatch of the same run id reaches this branch; the
            // Session's run-count limit is enforced inside admission (Session row lock) and answers
            // 409 CHAT_IN_PROGRESS from ChatSubmissionService. Borrowed slots must not survive.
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
                    // 0689 B3/A4b: no caller can name a run PRINCIPAL — that parameter (agentPrincipalId)
                    // is gone. The TO-owned responder is the only attribution input.
                    q.runId, q.sessionId, q.userId, q.workspaceId, q.branchId, q.idempotencyKey, q.requestHash,
                    // DEV-017 §4: the binding recorded for this submission, never a re-read of the
                    // Session row — a re-bind that lands mid-submission must not retarget this Run.
                    q.provider, q.model, q.toolMode,
                    q.boundAtSubmissionAdmission ? q.frozenConnectionId : q.session.getProviderConnectionId(),
                    q.boundAtSubmissionAdmission ? q.frozenConnectionRevision : q.session.getConnectionRevision(),
                    c.lifecycle.instanceId(), q.requestId, q.content, q.attachmentsJson, q.attachmentIds,
                    q.responderParticipantId,
                    ChatDeliveryPayload.toJson(c.objectMapper, q.toParticipantIds, q.ccParticipantIds));
            q.chatRun = submission.run();
            if (!q.admission.isEmpty() && !q.admission.covers(q.chatRun.getProviderConnectionId(),
                    q.chatRun.getProvider(), q.chatRun.getModel())) {
                // The Session was re-bound between admission and persist, so the borrowed slots
                // belong to a different connection/provider/model key: drop them and let the
                // worker's issue() acquire for the key the run actually carries.
                ChatController.logger.warn("[LIFECYCLE] service=cp event=chat_admission_key_changed q.requestId={} q.sessionId={} q.runId={}"
                                + " addressKey={}/{}/{} runKey={}/{}/{} action=release_admission_and_reacquire",
                        q.requestId, q.sessionId, q.runId,
                        q.admission.connectionId(), q.admission.providerId(), q.admission.model(),
                        q.chatRun.getProviderConnectionId(), q.chatRun.getProvider(), q.chatRun.getModel());
                c.governor.releaseRun(q.runId);
                q.admission = com.cc01cc.p.xihe.cp.chat.ChatProviderLeasePort.Admission.none();
                // task-1200 / task-1239: releaseRun dropped every lease bound to this run, including both
                // run-ceiling slots, which do NOT depend on the connection key. Re-bind them so the
                // workspace AND principal ceilings keep holding for the life of this run.
                c.governor.bindToRun(q.runId, q.runAdmission.leases());
            }
            q.userMessage = submission.userMessage();
            // task-2197: a successful send persists this turn's effective TO as the next default.
            c.sessionParticipantService.replaceDefaultTo(
                    UUID.fromString(q.sessionId), q.toParticipantIds);

            if (!q.attachmentIds.isEmpty()) {
                ChatController.logger.debug("[LIFECYCLE] service=cp event=chat_attachments_linked q.runId={} count={}",
                        q.runId, q.attachmentIds.size());
            }

            ChatController.logger.info("[LIFECYCLE] service=cp event=chat_message_persisted q.requestId={} q.sessionId={} q.runId={} messageId={} attachments={}",
                    q.requestId, q.sessionId, q.runId, q.userMessage.getId(), q.attachmentIds.size());

            // Agent down with a previously ready LLM -> queue transport recovery.
            if (q.transportOnlyFailure) {
                c.chatSubmissionService.persistRunStatus(q.chatRun, "queued");
                boolean queued = c.requestQueue.enqueue(
                        q.sessionId, q.content, q.provider, q.model, q.toolMode, q.attachmentInfos,
                        q.userId, q.workspaceId, q.requestId, q.runId, q.perCallTimeouts.values());
                if (queued) {
                    // The run is parked for transport recovery: no run is executing, so the
                    // admission slots must not stay borrowed (the queued dispatch acquires its own).
                    c.governor.releaseRun(q.runId);
                    // The slots are gone, so the worker must not treat itself as already admitted —
                    // otherwise a flag would suppress the acquire and the ceiling would be bypassed.
                    q.admission = com.cc01cc.p.xihe.cp.chat.ChatProviderLeasePort.Admission.none();
                    // task-131: the parked run is no longer being driven, so it must stop looking
                    // like "someone is running it" to the recovery drain — otherwise the drain's own
                    // claim guard rejects the run that this very request just parked (measured: run
                    // goes failed/CHAT_IN_PROGRESS and the message is never delivered).
                    // The one place the handoff clock is sampled: reconciliation compares it against
                // RequestQueue.TTL_SECONDS, so the two sides must stay in sync.
                c.activeRunRegistry.markHandedOff(q.sessionId, q.runId, java.time.Instant.now());
                    ChatController.logger.info("[LIFECYCLE] service=cp event=chat_run_queued q.requestId={} q.sessionId={} q.runId={} reason=agent_down",
                            q.requestId, q.sessionId, q.runId);
                    q.handedOff = true;
                    // task-134 A1: the health snapshot at the top of this method was read *before*
                    // the agent came back, so this request can be parked strictly after the recovery
                    // drain already scanned an empty queue. Nothing would scan it again (the drain
                    // only fires on down→up), so drain it here while the agent is up.
                    if (c.healthMonitor.isAgentUp()) {
                        c.lifecycle.drainQueuedRequests();
                    }
                    return ResponseEntity.accepted().body(c.support.runAcceptedBody(q.chatRun, "queued", q.sessionId,
                        q.userMessage.getId(), q.runId, "agent_down"));
                }
                c.chatSubmissionService.persistRunStatus(q.chatRun, "accepted");
            }

            // task-443 (F-12 / D-1273): an explicit empty toParticipantIds array means the caller
            // cleared every TO chip — notify nobody. The user Message stays in the conversation
            // (persisted above) and the Run is terminalized with an explicit outcome instead of being
            // dispatched, so "nobody answered" is observable, not a silent loss (contrast the mention
            // fallback below, which answers here when it finds no recipient). No fan-out: nobody is
            // named. An absent field (legacy single-responder) and a non-empty TO never enter here.
            if (q.explicitNoResponder) {
                c.chatRunLifecycleService.transition(q.runId, List.of("accepted"), "succeeded",
                        ChatController.SUPPRESSED_NO_RESPONDER, null, null, 0, 0, null);
                // No dispatch will use the borrowed slots (queued-path lifecycle, PLAN-0622 D28).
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

            // PLAN-0648 D1 (interim ruling): an explicit @ of another participant outranks the
            // the default TO's default answer. The Run still exists as the mention-wake anchor and the
            // user Message stays in the conversation, but the default TO must not answer: the Run is
            // terminalized with an explicit outcome instead of being dispatched, so "who replied"
            // stays observable (a silent non-dispatch would look like a stuck Run).
            // D-1438 (task-48): the roster is session-scoped (session_participants has no
            // workspace_id, V92:50-72), so an independent session has @-mentions like any other.
        return null;
    }

    ResponseEntity<Map<String, Object>> dispatch() {
            List<MentionParser.RosterEntry> roster = c.support.mentionRoster(q.userId, q.workspaceId, q.sessionId);
            MentionParser.ParseResult mentions = MentionParser.parse(q.content, roster);
            // task-66② (D-1884-B): a mistyped @name in the composer used to leave NO visible trace —
            // not on the message the sender just wrote, and (until the matching change in
            // WakeFanOutService.runSerial) not even in the durable trail: only a log line. The sender
            // saw their own「已交给 @ewLeadX」and had no way to learn nobody was woken.
            // Projected here, unconditionally and BEFORE the branches below, because the miss belongs
            // to the message the sender wrote — not to whichever dispatch path answers it. Same cell
            // as the agent path (delivery.unresolved), same tokens, no new concept.
            c.chatSubmissionService.patchUnresolvedDelivery(q.userMessage, mentions.unresolvedTokens());
            // PLAN-0665 M1: TO targets own their run — the mention/cc round skips them so one
            // message can never create two runs for the same participant.
            Set<UUID> toTargetIds = q.toParticipantIds.isEmpty() ? new HashSet<>() : new HashSet<>(q.toParticipantIds);
            // task-1365：没有显式 TO 时，除主回答者外的策略性 responder 也各得一个 run
            // （ALWAYS 全响应；WHEN_MENTIONED 仅在被 @ 时进入这个列表）。
            List<UUID> extraResponders = new ArrayList<>();
            if (q.toParticipantIds.isEmpty() && q.responders != null && q.responders.size() > 1) {
                for (int i = 1; i < q.responders.size(); i++) {
                    extraResponders.add(q.responders.get(i).participantId());
                }
                // 同一个成员不能既由 targetedFanOut 派生 run，又被 mention/cc 扇出再派生一次。
                toTargetIds.addAll(extraResponders);
            }
            // task-87: an explicit TO set whose every target is HUMAN has no responder at all — a
            // HUMAN target is a notification, never an answer (task-65). Mirror the explicit-empty-TO
            // suppression (task-443 / D-1273) but keep the notifications the sender asked for: the
            // named people still hear about it, and "nobody answered" stays observable on the Run.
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
            // PLAN-0624 M4 (D24-10): mention fan-out rides the accepted submission — the
            // recipients answer serially on the session executor, never on this thread.
            // PLAN-0630 M5b (D30-14): the composer's cc observer list rides the same round —
            // observers get a notify signal only, never a run of their own.
            // task-87: the set below is built once, above both the accept and the suppression paths.
            // D-1438 (task-48): fan-out is session+principal scoped, not workspace scoped — an
            // independent session's TO/CC round runs exactly like a workspace session's.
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
                // PLAN-0665 Q1 + task-87: this Run is answered by the TO target that can ANSWER
                // (runIds[0]); every OTHER target — a HUMAN in any position included — travels the
                // single TargetedWake entry. Removing the owner by identity instead of by index is
                // what makes [human, agent] and [agent, human] the same request.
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
