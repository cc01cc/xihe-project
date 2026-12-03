package com.cc01cc.p.xihe.cp.egress;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestConstructor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EgressDlpPolicyTest {

    private static final EgressDlpPolicy.BindingFacts BOUND =
            new EgressDlpPolicy.BindingFacts("credential-1", "api.example.test");

    @Test
    void defaultsToObserveAndAuditWithoutBlocking() {
        EgressDlpPolicy policy = EgressDlpPolicy.observeByDefault();

        EgressDlpPolicy.Decision decision = policy.evaluate(
                "unbound.example.test", BOUND, "credential-1", "remote_search");

        assertEquals(EgressDlpPolicy.Outcome.OBSERVED, decision.outcome());
        assertEquals(EgressDlpPolicy.Mode.OBSERVE, decision.mode());
        assertFalse(decision.blocked());
        assertEquals("credential_target_mismatch", decision.reason());
    }

    @Test
    void enforceBlocksMismatchedAndUnboundTargets() {
        EgressDlpPolicy policy = new EgressDlpPolicy(
                EgressDlpPolicy.Mode.ENFORCE, List.of());

        EgressDlpPolicy.Decision mismatch = policy.evaluate(
                "unbound.example.test", BOUND, "credential-1", "remote_search");
        EgressDlpPolicy.Decision unresolved = policy.evaluate(
                "api.example.test", null, "credential-1", "remote_search");

        assertTrue(mismatch.blocked());
        assertEquals("credential_target_mismatch", mismatch.reason());
        assertTrue(unresolved.blocked());
        assertEquals("credential_binding_unavailable", unresolved.reason());
    }

    @Test
    void enforceAllowsAlreadyBoundHost() {
        EgressDlpPolicy policy = new EgressDlpPolicy(
                EgressDlpPolicy.Mode.ENFORCE, List.of());

        EgressDlpPolicy.Decision decision = policy.evaluate(
                "API.EXAMPLE.TEST", BOUND, "credential-1", "remote_search");

        assertEquals(EgressDlpPolicy.Outcome.OBSERVED, decision.outcome());
        assertFalse(decision.blocked());
        assertTrue(decision.credentialTargetBound());
        assertEquals("credential_target_bound", decision.reason());
    }

    @Test
    void toolScopeCanTightenASingleToolWithoutGlobalPolicy() {
        EgressDlpPolicy policy = new EgressDlpPolicy(
                EgressDlpPolicy.Mode.OBSERVE,
                List.of(new EgressDlpPolicy.Binding("tool", "remote_search", EgressDlpPolicy.Mode.ENFORCE)));

        assertTrue(policy.evaluate("unbound.example.test", BOUND,
                "credential-1", "remote_search").blocked());
        assertFalse(policy.evaluate("unbound.example.test", BOUND,
                "credential-1", "write_file").blocked());
    }

    @Test
    void parsesScopeBindingsAndRejectsInvalidMode() {
        EgressDlpPolicy policy = new EgressDlpPolicy(
                "warn", "tool:remote_search:enforce; target:api.example.test:warn");

        EgressDlpPolicy.Decision target = policy.evaluate(
                "api.example.test", BOUND, "credential-1", "other_tool");

        assertEquals(EgressDlpPolicy.Mode.WARN, target.mode());
        assertEquals(EgressDlpPolicy.Scope.TARGET, target.scope());
    }

    @Test
    void resolvesHostOnlyFromAbsoluteUrl() {
        assertEquals("api.example.test",
                EgressDlpPolicy.hostFromUrl("https://api.example.test/v1/chat"));
        assertEquals("", EgressDlpPolicy.hostFromUrl("not-a-url"));
        assertEquals("", EgressDlpPolicy.hostFromUrl(null));
    }

    /**
     * The policy is a container bean as well as a pure unit. A second public
     * constructor without @Autowired made Spring look for a no-arg constructor
     * and abort the whole CP context while unit tests stayed green.
     */
    @SpringBootTest
    @TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
    static class ContainerWiring {

        @Autowired
        private EgressDlpPolicy policy;

        @Test
        void springCanConstructTheConfiguredPolicyBean() {
            assertNotNull(policy);
            assertEquals(EgressDlpPolicy.Mode.OBSERVE,
                    policy.evaluate("api.example.test", BOUND, "credential-1", "remote_search").mode());
        }
    }
}
