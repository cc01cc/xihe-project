package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.policy.GrantAuthorizationService;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.service.SessionReadAccess;
import com.cc01cc.p.xihe.cp.service.SessionReadService;
import com.cc01cc.p.xihe.cp.service.WakeDispatchService;
import org.springframework.stereotype.Component;

import java.util.List;

/** The fixed wake_agent action; it delegates to the existing wake dispatcher. */
@Component
public class TriggerWakeAgentAction implements TriggerActionExecutor {

    private final WakeDispatchService wakeDispatch;
    private final SessionParticipantRepository participants;
    private final SessionReadService sessionReads;
    private final SessionReadAccess sessionAccess;
    private final GrantAuthorizationService grants;
    private final TriggerRecipientResolver recipients;
    private final ChatRunRepository chatRuns;

    public TriggerWakeAgentAction(WakeDispatchService wakeDispatch,
                                  SessionParticipantRepository participants,
                                  SessionReadService sessionReads,
                                  SessionReadAccess sessionAccess,
                                  GrantAuthorizationService grants,
                                  TriggerRecipientResolver recipients,
                                  ChatRunRepository chatRuns) {
        this.wakeDispatch = wakeDispatch;
        this.participants = participants;
        this.sessionReads = sessionReads;
        this.sessionAccess = sessionAccess;
        this.grants = grants;
        this.recipients = recipients;
        this.chatRuns = chatRuns;
    }

    @Override
    public ActionOutcome execute(
            TriggerRecords.DeliveryContext context) {
        TriggerActionSpec.WakeAgent spec;
        try {
            spec = TriggerActionSpec.wakeAgent(context.subscription().actionSpec());
        } catch (IllegalArgumentException invalid) {
            return deadLetter("invalid_action_spec", invalid.getMessage());
        }

        try {
            SessionParticipant participant = participants.findById(spec.participantId())
                    .orElse(null);
            if (participant == null || participant.getDisabledAt() != null) {
                return deadLetter("target_gone", "wake target participant is gone or disabled");
            }
            if (!SessionParticipant.KIND_AGENT.equals(participant.getPrincipalKind())) {
                return deadLetter("target_not_agent", "wake_agent requires an AGENT participant");
            }
            if (participant.getSessionId() == null) {
                return deadLetter("target_gone", "wake target has no session");
            }
            String sessionId = participant.getSessionId().toString();
            String eventSession = context.event().payload().path("sessionId").asText(null);
            if (eventSession != null && !eventSession.isBlank() && !eventSession.equals(sessionId)) {
                return deadLetter("target_gone", "wake target belongs to a different session");
            }

            SessionReadService.SessionPathView session = sessionReads
                    .findById(participant.getSessionId()).orElse(null);
            if (session == null) {
                return deadLetter("target_gone", "wake target session is gone");
            }
            if (session.workspaceId() != null
                    && !session.workspaceId().equals(context.event().workspaceId().toString())) {
                return deadLetter("target_gone", "wake target is outside the event workspace");
            }
            if (!recipients.ownerCanRead(context)) {
                return deadLetter("forbidden", "subscription owner can no longer read the event");
            }
            if (!ownerCanWake(context, session)) {
                return deadLetter("forbidden",
                        "subscription owner no longer holds SPAWN_AGENT for this session");
            }

            String idempotencyKey = "automation:" + context.claim().id();
            ChatRun replay = chatRuns.findByUserIdAndSessionIdAndIdempotencyKey(
                    session.userId(), session.id().toString(), idempotencyKey).orElse(null);
            if (replay != null) {
                return TriggerActionExecutor.ActionOutcome.succeeded(
                        "chat_run:" + replay.getId(), List.of());
            }
            WakeDispatchService.WakeFireResult result = wakeDispatch.fire(
                    spec.participantId(), runTriggerSource(context.event().type()),
                    "automation", idempotencyKey, participant.getSessionId(), null, null,
                    TriggerRecords.Origin.fromEvent(context.event()));
            if (result.dispatched()) {
                String resultRef = result.runId() == null
                        ? "wake:" + idempotencyKey
                        : "chat_run:" + result.runId();
                return TriggerActionExecutor.ActionOutcome.succeeded(resultRef, List.of());
            }
            if ("deferred".equals(result.outcome())) {
                return TriggerActionExecutor.ActionOutcome.retryable(
                        "session_capacity_deferred", "wake was deferred by session admission");
            }
            if ("refused".equals(result.outcome()) || "notify".equals(result.outcome())) {
                return deadLetter("wake_refused",
                        result.detail() == null ? result.outcome() : result.detail());
            }
            return TriggerActionExecutor.ActionOutcome.succeeded(
                    "wake:" + idempotencyKey + ":" + result.outcome(), List.of());
        } catch (CpApiException refused) {
            if (refused.getStatus().value() == 404) {
                return TriggerActionExecutor.ActionOutcome.targetGone(
                        refused.getMessage());
            }
            return deadLetter(refused.getCode(), refused.getMessage());
        }
    }

    private boolean ownerCanWake(TriggerRecords.DeliveryContext context,
                                 SessionReadService.SessionPathView session) {
        TriggerRecords.Subscription subscription = context.subscription();
        String ownerId = subscription.ownerPrincipalId().toString();
        if ("user".equals(subscription.ownerPrincipalKind())) {
            sessionAccess.requireReadable(ownerId, context.event().workspaceId().toString(),
                    session.id().toString());
            return grants.allowsUserOnly(new PolicyRequest(
                    "trigger.wake_agent",
                    List.of(ToolFaceRegistry.ACTION_SPAWN_AGENT),
                    List.of("*"), ToolShape.OPAQUE, ownerId,
                    context.event().workspaceId().toString(), session.id().toString(),
                    null, null));
        }
        return grants.allows(new PolicyRequest(
                "trigger.wake_agent",
                List.of(ToolFaceRegistry.ACTION_SPAWN_AGENT),
                List.of("*"), ToolShape.OPAQUE, session.userId(),
                context.event().workspaceId().toString(), session.id().toString(),
                ownerId, null));
    }

    private static String runTriggerSource(TriggerTypes.EventType eventType) {
        return switch (eventType) {
            case SCHEDULE_DUE -> "schedule";
            case CHAT_RUN_TERMINAL -> "chain";
            default -> "user";
        };
    }

    private static TriggerActionExecutor.ActionOutcome deadLetter(String code, String detail) {
        return TriggerActionExecutor.ActionOutcome.deadLetter(code, detail);
    }
}
