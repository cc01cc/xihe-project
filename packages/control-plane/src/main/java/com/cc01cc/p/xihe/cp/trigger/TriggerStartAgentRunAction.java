package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.chat.SessionWakeupService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.policy.GrantAuthorizationService;
import com.cc01cc.p.xihe.cp.policy.PolicyRequest;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.service.SessionReadAccess;
import com.cc01cc.p.xihe.cp.service.SessionReadService;
import org.springframework.stereotype.Component;

import java.util.List;

/** The fixed start_agent_run action; it uses the existing Session admission path. */
@Component
public class TriggerStartAgentRunAction implements TriggerActionExecutor {

    private final SessionWakeupService sessionWakeup;
    private final SessionReadService sessionReads;
    private final SessionReadAccess sessionAccess;
    private final GrantAuthorizationService grants;
    private final TriggerRecipientResolver recipients;
    private final ChatRunRepository chatRuns;

    public TriggerStartAgentRunAction(SessionWakeupService sessionWakeup,
                                      SessionReadService sessionReads,
                                      SessionReadAccess sessionAccess,
                                      GrantAuthorizationService grants,
                                      TriggerRecipientResolver recipients,
                                      ChatRunRepository chatRuns) {
        this.sessionWakeup = sessionWakeup;
        this.sessionReads = sessionReads;
        this.sessionAccess = sessionAccess;
        this.grants = grants;
        this.recipients = recipients;
        this.chatRuns = chatRuns;
    }

    @Override
    public ActionOutcome execute(
            TriggerRecords.DeliveryContext context) {
        TriggerActionSpec.StartAgentRun spec;
        try {
            spec = TriggerActionSpec.startAgentRun(context.subscription().actionSpec());
        } catch (IllegalArgumentException invalid) {
            return deadLetter("invalid_action_spec", invalid.getMessage());
        }

        try {
            SessionReadService.SessionPathView session = sessionReads.findById(spec.sessionId())
                    .orElse(null);
            if (session == null) {
                return TriggerActionExecutor.ActionOutcome.targetGone(
                        "start_agent_run target session is gone");
            }
            if (session.workspaceId() != null
                    && !session.workspaceId().equals(context.event().workspaceId().toString())) {
                return deadLetter("target_gone", "target session is outside the event workspace");
            }
            if (!recipients.ownerCanRead(context)) {
                return deadLetter("forbidden", "subscription owner can no longer read the event");
            }
            if (!ownerCanRun(context, session)) {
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
            SessionWakeupService.WakeupResult result = sessionWakeup.wakeup(
                    session.id().toString(), session.userId(), session.workspaceId(),
                    spec.prompt(), idempotencyKey, null,
                    TriggerRecords.Origin.fromEvent(context.event()));
            if (result.started()) {
                return TriggerActionExecutor.ActionOutcome.succeeded(
                        "chat_run:" + result.runId(), List.of());
            }
            return TriggerActionExecutor.ActionOutcome.retryable(
                    "session_capacity_deferred", "agent run admission deferred the wake");
        } catch (SessionWakeupService.TargetGoneException gone) {
            return TriggerActionExecutor.ActionOutcome.targetGone(gone.getMessage());
        } catch (CpApiException refused) {
            int status = refused.getStatus().value();
            if (status == 404) {
                return TriggerActionExecutor.ActionOutcome.targetGone(refused.getMessage());
            }
            if (status == 409 || status == 429 || status >= 500) {
                return TriggerActionExecutor.ActionOutcome.retryable(
                        refused.getCode(), refused.getMessage());
            }
            return deadLetter(refused.getCode(), refused.getMessage());
        }
    }

    private boolean ownerCanRun(TriggerRecords.DeliveryContext context,
                                SessionReadService.SessionPathView session) {
        TriggerRecords.Subscription subscription = context.subscription();
        String ownerId = subscription.ownerPrincipalId().toString();
        if ("user".equals(subscription.ownerPrincipalKind())) {
            sessionAccess.requireReadable(ownerId, context.event().workspaceId().toString(),
                    session.id().toString());
            return grants.allowsUserOnly(new PolicyRequest(
                    "trigger.start_agent_run",
                    List.of(ToolFaceRegistry.ACTION_SPAWN_AGENT),
                    List.of("*"), ToolShape.OPAQUE, ownerId,
                    context.event().workspaceId().toString(), session.id().toString(),
                    null, null));
        }
        return grants.allows(new PolicyRequest(
                "trigger.start_agent_run",
                List.of(ToolFaceRegistry.ACTION_SPAWN_AGENT),
                List.of("*"), ToolShape.OPAQUE, session.userId(),
                context.event().workspaceId().toString(), session.id().toString(),
                ownerId, null));
    }

    private static TriggerActionExecutor.ActionOutcome deadLetter(String code, String detail) {
        return TriggerActionExecutor.ActionOutcome.deadLetter(code, detail);
    }
}
