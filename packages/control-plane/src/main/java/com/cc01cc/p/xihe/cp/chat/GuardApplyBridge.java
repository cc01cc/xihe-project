package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.policy.HookAdvisor;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.policy.HookVerdict;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.policy.service.GuardConfigureGrantReader;
import com.cc01cc.p.xihe.cp.trigger.GuardApplyPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Component
public class GuardApplyBridge implements GuardApplyPort {
    private static final Logger logger = LoggerFactory.getLogger(GuardApplyBridge.class);
    private final JdbcTemplate jdbc;
    private final AdviceMergeService advice;
    private final HookAdvisorRegistry advisors;
    private final AgentPrincipalRepository principals;
    private final WorkspaceAgentRepository bindings;
    private final GuardConfigureGrantReader grants;
    public GuardApplyBridge(JdbcTemplate jdbc, AdviceMergeService advice,
                            HookAdvisorRegistry advisors, AgentPrincipalRepository principals,
                            WorkspaceAgentRepository bindings,
                            GuardConfigureGrantReader grants) {
        this.jdbc = jdbc;
        this.advice = advice;
        this.advisors = advisors;
        this.principals = principals;
        this.bindings = bindings;
        this.grants = grants;
    }
    @Override
    public Prepared prepare(TriggerRecords.DeliveryContext context, String advisorKind,
                            String recommendation, ObjectNode beforeDoc) {
        if (context == null || context.subscription() == null || context.event() == null) {
            return Prepared.advice("apply:context_missing");
        }
        if (beforeDoc == null || !beforeDoc.isObject()) {
            return Prepared.advice("apply:before_invalid");
        }
        String surface = GuardSurfaceNarrowing.surfaceOf(context.event().type().wireName());
        if (surface == null || !GuardSurfaceNarrowing.APPLICABLE_KINDS.contains(advisorKind)) {
            return Prepared.advice("apply:not_applicable");
        }
        UUID guardPrincipalId = context.subscription().ownerPrincipalId();
        UUID workspaceId = context.event().workspaceId();
        if (guardPrincipalId == null || workspaceId == null
                || !ownerBound(guardPrincipalId, workspaceId)) {
            return Prepared.advice("apply:owner_unavailable");
        }
        List<HookAdvisor> selected = advisors.byKind(advisorKind);
        if (selected.isEmpty()) {
            return Prepared.advice("apply:advisor_unregistered");
        }
        List<AdviceMergeService.Advice> verdicts;
        try {
            verdicts = advice.advise(context.event().type().wireName(), context.event().payload(),
                    UUID.fromString(context.event().subjectId()), parseRunId(context.event()),
                    guardPrincipalId, workspaceId, selected);
        } catch (RuntimeException failure) {
            logger.warn("[LIFECYCLE] service=cp event=guard_apply_advice_failed runId={}"
                            + " failureType={}", context.event().subjectId(),
                    failure.getClass().getSimpleName());
            return Prepared.advice("apply:advice_failed");
        }
        if (verdicts == null || verdicts.isEmpty()) {
            return Prepared.advice("apply:advice_empty");
        }
        Optional<HookVerdict> allow = verdicts.stream()
                .map(AdviceMergeService.Advice::verdict)
                .filter(value -> value != null && HookVerdict.ALLOW.equals(value.decision()))
                .findFirst();
        if (allow.isEmpty()) {
            return Prepared.advice("apply:advice_not_allow");
        }
        GuardConfigureGrantReader.Snapshot snapshot = grants.snapshot(guardPrincipalId);
        if (!snapshot.configureGranted()) {
            return Prepared.advice("apply:no_central_grant");
        }
        GuardSurfaceNarrowing.Decision narrowed = GuardSurfaceNarrowing.decide(
                surface, advisorKind, recommendation, beforeDoc, MAPPER);
        if (!narrowed.accepted()) {
            return Prepared.advice("apply:" + narrowed.reason());
        }
        return new Prepared(true, "apply:" + narrowed.reason(), beforeDoc.deepCopy(),
                narrowed.after(), snapshot.grantRefs());
    }
    private boolean ownerBound(UUID principalId, UUID workspaceId) {
        Optional<AgentPrincipal> principal = principals.findById(principalId);
        if (principal.isEmpty() || principal.get().getDisabledAt() != null) {
            return false;
        }
        return bindings.findByIdPrincipalId(principalId).stream()
                .anyMatch(binding -> workspaceId.equals(binding.getId().getWorkspaceId()));
    }
    private static UUID parseRunId(TriggerRecords.EventFact event) {
        String runId = event.payload().path("runId").asText("");
        if (runId.isBlank()) {
            runId = event.subjectId();
        }
        try {
            return UUID.fromString(runId);
        } catch (RuntimeException invalid) {
            return null;
        }
    }
    private static final tools.jackson.databind.ObjectMapper MAPPER =
            new tools.jackson.databind.ObjectMapper();
}
