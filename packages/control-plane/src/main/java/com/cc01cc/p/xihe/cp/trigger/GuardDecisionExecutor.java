package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Component
public class GuardDecisionExecutor implements TriggerDecisionExecutor {
    private static final Logger logger = LoggerFactory.getLogger(GuardDecisionExecutor.class);
    static final String ASK = "decision:ask";
    static final String DECIDED = "decision:decided:";
    private final DecisionRecordStore decisionStore;
    private final DecisionGuardPort guard;
    public GuardDecisionExecutor(DecisionRecordStore decisionStore, DecisionGuardPort guard) {
        this.decisionStore = decisionStore;
        this.guard = guard == null ? DecisionGuardPort.unavailable() : guard;
    }
    @Override
    public TriggerActionExecutor.ActionOutcome execute(TriggerRecords.DeliveryContext context) {
        if (context == null || context.subscription() == null || context.event() == null) {
            return ask();
        }
        if (context.leaseExpiresAt() != null && context.leaseExpiresAt().isBefore(Instant.now())) {
            return ask();
        }
        DecisionGuardAsk request;
        try {
            request = parse(context);
        } catch (RuntimeException invalid) {
            logger.warn("[LIFECYCLE] service=cp event=guard_decision_spec_invalid deliveryId={}"
                            + " failureType={}", deliveryId(context),
                    invalid.getClass().getName());
            return ask();
        }
        if (request == null) {
            return ask();
        }
        try {
            return decide(request);
        } catch (RuntimeException failure) {
            logger.warn("[LIFECYCLE] service=cp event=guard_decision_failed deliveryId={}"
                            + " failureType={}", deliveryId(context),
                    failure.getClass().getName());
            recordFailClosed(request, failure.getClass().getSimpleName());
            return ask();
        }
    }
    private void recordFailClosed(DecisionGuardAsk request, String failureType) {
        try {
            decisionStore.append(request.guardPrincipalId(), request.representedUserId(),
                    request.subjectKind(), request.subjectId(),
                    DecisionGuardRecord.Decision.defer(request.representedUserId().toString(),
                            0.0, List.of("policy:decision_guard.v1"),
                            "deferred: guard_failed " + failureType));
        } catch (RuntimeException recordFailed) {
            logger.warn("[LIFECYCLE] service=cp event=guard_record_write_failed subjectKind={}"
                            + " subjectId={} failureType={}", request.subjectKind().wireName(),
                    request.subjectId(), recordFailed.getClass().getName());
        }
    }
    private TriggerActionExecutor.ActionOutcome decide(DecisionGuardAsk request) {
        DecisionGuardRecord.Decision decision = guard.evaluate(request);
        if (decision == null || decision.outcome() == DecisionGuardRecord.Outcome.DEFER) {
            DecisionGuardRecord.Decision abstention = decision == null
                    ? DecisionGuardRecord.Decision.defer(request.representedUserId().toString(),
                            0.0, List.of("policy:decision_guard.v1"), "deferred: no guard wired")
                    : decision;
            decisionStore.append(request.guardPrincipalId(), request.representedUserId(),
                    request.subjectKind(), request.subjectId(), abstention);
            logger.info("[LIFECYCLE] service=cp event=guard_decision_deferred subjectKind={}"
                            + " subjectId={} reason={}", request.subjectKind().wireName(),
                    request.subjectId(), abstention.reason());
            return ask();
        }
        boolean applied;
        try {
            applied = guard.apply(request, decision.outcome());
        } catch (RuntimeException failure) {
            logger.warn("[LIFECYCLE] service=cp event=guard_decision_apply_failed subjectKind={}"
                            + " subjectId={} failureType={}", request.subjectKind().wireName(),
                    request.subjectId(), failure.getClass().getName());
            applied = false;
        }
        if (!applied) {
            decisionStore.append(request.guardPrincipalId(), request.representedUserId(),
                    request.subjectKind(), request.subjectId(),
                    DecisionGuardRecord.Decision.defer(request.representedUserId().toString(),
                            decision.confidence(), decision.basisRefs(),
                            "deferred: command_not_applied"));
            return ask();
        }
        decisionStore.append(request.guardPrincipalId(), request.representedUserId(),
                request.subjectKind(), request.subjectId(), decision);
        logger.info("[LIFECYCLE] service=cp event=guard_decision_recorded subjectKind={}"
                        + " subjectId={} outcome={}", request.subjectKind().wireName(),
                request.subjectId(), decision.outcome().wireName());
        return TriggerActionExecutor.ActionOutcome.succeeded(
                DECIDED + request.subjectKind().wireName() + ":" + request.subjectId(), List.of());
    }
    static DecisionGuardAsk parse(TriggerRecords.DeliveryContext context) {
        JsonNode payload = context.event().payload();
        if (payload == null || !payload.isObject()) {
            return null;
        }
        DecisionGuardRecord.SubjectKind subjectKind = switch (
                payload.path("subjectKind").asText("")) {
            case "approval" -> DecisionGuardRecord.SubjectKind.APPROVAL;
            case "user_question" -> DecisionGuardRecord.SubjectKind.USER_QUESTION;
            default -> null;
        };
        if (subjectKind == null) {
            return null;
        }
        String subjectId = payload.path("subjectId").asText("");
        String onBehalf = payload.path("onBehalfOfUserId").asText("");
        String subjectUser = payload.path("subjectUserId").asText("");
        if (subjectId.isBlank() || onBehalf.isBlank() || subjectUser.isBlank()) {
            return null;
        }
        UUID represented;
        UUID guardPrincipal;
        try {
            represented = UUID.fromString(onBehalf);
            guardPrincipal = context.subscription().createdByPrincipalId();
        } catch (RuntimeException invalid) {
            return null;
        }
        if (guardPrincipal == null) {
            return null;
        }
        String actionClass = subjectKind == DecisionGuardRecord.SubjectKind.APPROVAL
                ? payload.path("actionClass").asText("")
                : "write";
        return new DecisionGuardAsk(
                payload.path("sessionId").asText(""),
                payload.path("tool").asText(""),
                actionClass,
                subjectKind,
                subjectId,
                subjectUser,
                represented,
                guardPrincipal,
                context.event().workspaceId(),
                context.subscription().eventType(),
                payload.path("answerBody").asText(""));
    }
    private static TriggerActionExecutor.ActionOutcome ask() {
        return TriggerActionExecutor.ActionOutcome.succeeded(ASK, List.of());
    }
    private static UUID deliveryId(TriggerRecords.DeliveryContext context) {
        return context != null && context.claim() != null ? context.claim().id() : null;
    }
}
