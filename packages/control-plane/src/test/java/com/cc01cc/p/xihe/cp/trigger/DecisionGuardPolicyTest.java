package com.cc01cc.p.xihe.cp.trigger;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * task-1913: the pure decision matrix of the guard.
 *
 * <p>The guard is the user's proxy: only an explicit grant, an enabled profile, a low-risk
 * reversible action, the represented user as the subject, and confidence at/above the threshold
 * may produce ALLOW. Everything else DEFERs; a user deny preference produces DENY.</p>
 */
class DecisionGuardPolicyTest {

    private static final String USER = "11111111-1111-1111-1111-111111111111";
    private static final List<String> BASIS = List.of("grant:decide_on_behalf:user:" + USER
            + ":22222222-2222-2222-2222-222222222222", "policy:decision_guard.v1");

    private static DecisionGuardPolicy.Facts facts(String actionClass, String subjectUser,
                                                   boolean grant, boolean profileEnabled,
                                                   double confidence) {
        return new DecisionGuardPolicy.Facts(USER, subjectUser, actionClass, "workspace_write",
                grant, profileEnabled, confidence, DecisionGuardPolicy.DEFAULT_MIN_CONFIDENCE,
                List.of("read", "write"), List.of(), BASIS);
    }

    @Test
    void grantedLowRiskReversibleWriteIsAllowed() {
        DecisionGuardPolicy.Verdict verdict = DecisionGuardPolicy.evaluate(
                facts("write", USER, true, true, 0.95));
        assertEquals(DecisionGuardRecord.Outcome.ALLOW, verdict.decision().outcome());
        assertEquals("allowed", verdict.reasonCode());
        assertEquals(USER, verdict.decision().onBehalfOfUserId());
        assertEquals(true, verdict.decision().reversible());
        assertEquals(0.95, verdict.decision().confidence());
        assertEquals(BASIS, verdict.decision().basisRefs());
        assertEquals(USER, verdict.decision().onBehalfOfUserId());
    }

    @Test
    void noGrantDefersEvenForALowRiskAction() {
        DecisionGuardPolicy.Verdict verdict = DecisionGuardPolicy.evaluate(
                facts("write", USER, false, true, 0.99));
        assertEquals(DecisionGuardRecord.Outcome.DEFER, verdict.decision().outcome());
        assertEquals("no_grant", verdict.reasonCode());
    }

    @Test
    void disabledProfileDefersEvenWithAGrant() {
        DecisionGuardPolicy.Verdict verdict = DecisionGuardPolicy.evaluate(
                facts("write", USER, true, false, 0.99));
        assertEquals(DecisionGuardRecord.Outcome.DEFER, verdict.decision().outcome());
        assertEquals("profile_disabled", verdict.reasonCode());
    }

    @Test
    void aDifferentSubjectUserIsAlwaysDeferred() {
        DecisionGuardPolicy.Verdict verdict = DecisionGuardPolicy.evaluate(
                facts("write", "33333333-3333-3333-3333-333333333333", true, true, 0.99));
        assertEquals(DecisionGuardRecord.Outcome.DEFER, verdict.decision().outcome());
        assertEquals("cross_user", verdict.reasonCode());
    }

    @Test
    void irreversibleAndSensitiveActionsAreDeferred() {
        for (String action : List.of("delete", "credential_use", "credential_manage", "approve",
                "CREATE_ACCOUNT", "MANAGE_ROLES", "AGENT_OWNER_BREAK_GLASS",
                "VIEW_SECRET_CONTENT")) {
            DecisionGuardPolicy.Verdict verdict = DecisionGuardPolicy.evaluate(
                    facts(action, USER, true, true, 0.99));
            assertEquals(DecisionGuardRecord.Outcome.DEFER, verdict.decision().outcome(),
                    "sensitive action must defer: " + action);
            assertEquals("sensitive_action", verdict.reasonCode(), action);
        }
    }

    @Test
    void outOfScopeActionIsDeferred() {
        DecisionGuardPolicy.Verdict verdict = DecisionGuardPolicy.evaluate(
                facts("exec", USER, true, true, 0.99));
        assertEquals(DecisionGuardRecord.Outcome.DEFER, verdict.decision().outcome());
        assertEquals("out_of_scope", verdict.reasonCode());
    }

    @Test
    void belowConfidenceIsDeferred() {
        DecisionGuardPolicy.Verdict verdict = DecisionGuardPolicy.evaluate(
                facts("write", USER, true, true, 0.10));
        assertEquals(DecisionGuardRecord.Outcome.DEFER, verdict.decision().outcome());
        assertEquals("below_confidence", verdict.reasonCode());
    }

    @Test
    void anExplicitUserDenyPreferenceProducesDeny() {
        DecisionGuardPolicy.Facts denied = new DecisionGuardPolicy.Facts(USER, USER, "read",
                "workspace_read", true, true, 0.95,
                DecisionGuardPolicy.DEFAULT_MIN_CONFIDENCE, List.of("read", "write"),
                List.of("read"), BASIS);
        DecisionGuardPolicy.Verdict verdict = DecisionGuardPolicy.evaluate(denied);
        assertEquals(DecisionGuardRecord.Outcome.DENY, verdict.decision().outcome());
        assertEquals("user_denied", verdict.reasonCode());
    }

    @Test
    void thresholdCannotBeLoweredBelowTheDefault() {
        DecisionGuardPolicy.Facts weakened = new DecisionGuardPolicy.Facts(USER, USER, "write",
                "workspace_write", true, true, 0.50, 0.1,
                List.of("read", "write"), List.of(), BASIS);
        DecisionGuardPolicy.Verdict verdict = DecisionGuardPolicy.evaluate(weakened);
        assertEquals(DecisionGuardRecord.Outcome.DEFER, verdict.decision().outcome());
        assertEquals("below_confidence", verdict.reasonCode());
    }
}
