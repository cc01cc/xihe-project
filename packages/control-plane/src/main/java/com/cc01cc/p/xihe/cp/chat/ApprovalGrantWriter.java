package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyEffect;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.policy.PolicyLayer;
import com.cc01cc.p.xihe.cp.policy.PolicyRuleService;
import com.cc01cc.p.xihe.cp.policy.ReusePolicy;
import com.cc01cc.p.xihe.cp.policy.SessionPolicyState;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.Objects;

@Component
public class ApprovalGrantWriter {
    private static final Logger logger = LoggerFactory.getLogger(ApprovalGrantWriter.class);
    public record RulePlan(String kind, String layer, String tool, String actionClass,
                           String resource, PolicyEffect effect) {}
    public record GrantContext(String tool, String argumentsHash, String modeAtGrant,
                               long policyRevision, Integer sandboxGeneration) {}
    private final PolicyEngine policyEngine;
    private final SessionPolicyState sessionState;
    private final PolicyRuleService ruleService;
    private final AuditLogger audit;
    public ApprovalGrantWriter(PolicyEngine policyEngine, SessionPolicyState sessionState,
                               PolicyRuleService ruleService, AuditLogger audit) {
        this.policyEngine = policyEngine;
        this.sessionState = sessionState;
        this.ruleService = ruleService;
        this.audit = audit;
    }
    public RulePlan prepare(ApprovalDecision decision, String tool, String userId, String workspaceId) {
        if (decision == null || !decision.kind().grantsRule()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "decision does not grant a rule");
        }
        ToolFaceRegistry.Face face = policyEngine.faceOf(tool, userId, workspaceId);
        String actionClass = face.actionClass();
        if (PolicyLayer.UNCLASSIFIED_ACTION.equals(actionClass)) {
            throw new CpApiException(HttpStatus.CONFLICT, "TOOL_UNCLASSIFIED",
                    "Tool is not classified; classify it before granting a rule: " + tool);
        }
        if (decision.actionClass() != null && !actionClass.equals(decision.actionClass())) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "actionClass is derived from the tool registry and cannot be overridden");
        }
        ReusePolicy.Tier tier = ReusePolicy.tierOf(decision.kind().wireName());
        if (!ReusePolicy.allows(tier, face.shape(), actionClass)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "REUSE_NOT_ALLOWED_FOR_SHAPE",
                    "The " + decision.kind().wireName() + " reuse tier is not allowed for this tool shape");
        }
        String layer = decision.kind() == ApprovalDecision.Kind.SESSION
                ? "session"
                : decision.effectiveLayer();
        PolicyEffect effect = decision.kind() == ApprovalDecision.Kind.REJECT_ALWAYS
                ? PolicyEffect.DENY : PolicyEffect.ALLOW;
        return new RulePlan(decision.kind().wireName(), layer, tool, actionClass,
                decision.effectiveResource(), effect);
    }
    public void commit(RulePlan plan, String sessionId, String userId, String workspaceId,
                       GrantContext context) {
        Objects.requireNonNull(plan, "plan");
        if ("session".equals(plan.layer())) {
            SessionPolicyState.Grant grant = sessionGrant(plan, context);
            if (grant == null) {
                logger.warn("[POLICY] event=session_grant_unavailable tool={} reason=missing_binding",
                        plan.tool());
                audit.record(sessionId, plan.tool(), "policy_grant_session_unavailable",
                        "session exact-reuse entry not written (missing arguments hash or sandbox generation)");
                return;
            }
            sessionState.addGrant(sessionId, grant);
            audit.record(sessionId, plan.tool(), "policy_grant_session",
                    "session exact-reuse mode=" + grant.modeAtGrant()
                            + " policyRevision=" + grant.policyRevision());
            return;
        }
        try {
            ruleService.create(plan.layer(), userId, workspaceId, false,
                    new PolicyRuleService.RuleInput(plan.actionClass(), plan.resource(),
                            plan.effect().name().toLowerCase(), 0, false));
        } catch (DataIntegrityViolationException e) {
            logger.info("[LIFECYCLE] service=cp event=approval_rule_already_present layer={} actionClass={}",
                    plan.layer(), plan.actionClass());
        }
        audit.record(sessionId, plan.tool(), "policy_rule_granted",
                plan.layer() + " " + plan.actionClass() + " \"" + plan.resource() + "\" "
                        + plan.effect().name().toLowerCase());
    }
    private static SessionPolicyState.Grant sessionGrant(RulePlan plan, GrantContext context) {
        if (context == null) {
            return null;
        }
        String hash = ReusePolicy.normalizeArgumentsHash(context.argumentsHash());
        if (hash == null || context.sandboxGeneration() == null) {
            return null;
        }
        return new SessionPolicyState.Grant(hash, plan.tool(), context.modeAtGrant(),
                context.policyRevision(), context.sandboxGeneration(), Instant.now());
    }
    public boolean wouldAllow(String tool, String sessionId, String userId, String workspaceId) {
        return policyEngine.evaluateVerdict(tool, "", sessionId, null, userId, workspaceId).effect()
                == PolicyEffect.ALLOW;
    }
    public PolicyContext loadContext(String userId, String workspaceId, String sessionId) {
        return policyEngine.loadContext(userId, workspaceId, sessionId);
    }
    public boolean wouldAllow(String tool, PolicyContext context, String sessionId) {
        return policyEngine.evaluateVerdict(context, tool, "", sessionId, null).effect()
                == PolicyEffect.ALLOW;
    }
}
