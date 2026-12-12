package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.ResourceExhaustedException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResourceGovernorPrincipalRunAdmissionTest {
    private static final String WORKSPACE = "11111111-1111-4111-8111-111111111111";
    private static final String OTHER_WORKSPACE = "22222222-2222-4222-8222-222222222222";
    private static final String PRINCIPAL_A = "agent:aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
    private static final String PRINCIPAL_B = "agent:bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
    private ResourceGovernor governorWith(int workspaceCeiling, Integer principalCeiling) {
        return new ResourceGovernor(new MutableClock(), workspaceCeiling, principalCeiling, Duration.ofMinutes(30));
    }
    @Test
    void secondRunOfTheSamePrincipalIsRefusedWithTheGovernors429Shape() {
        ResourceGovernor governor = governorWith(16, 1);
        governor.acquireRun(WORKSPACE, PRINCIPAL_A);
        ResourceExhaustedException refused = assertThrows(ResourceExhaustedException.class,
                () -> governor.acquireRun(WORKSPACE, PRINCIPAL_A));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, refused.getStatus(), "429, never 503");
        assertEquals("RESOURCE_EXHAUSTED", refused.getCode());
        assertEquals("RUN", refused.getResourceKind(), "the kind stays RUN; the layer is named by scope");
        assertEquals("run:principal:" + PRINCIPAL_A, refused.getScope(),
                "the scope must name the principal layer, not the workspace one");
        assertTrue(refused.getRetryAfterSeconds() >= 1, "a retry hint is always present");
        assertTrue(refused.getMessage().contains("run:principal:" + PRINCIPAL_A),
                "the detail names the refusing bucket: " + refused.getMessage());
    }
    @Test
    void anotherPrincipalInTheSameWorkspaceIsStillAdmitted() {
        ResourceGovernor governor = governorWith(16, 1);
        governor.acquireRun(WORKSPACE, PRINCIPAL_A);
        assertNotNull(governor.acquireRun(WORKSPACE, PRINCIPAL_B),
                "one subject filling its budget must not starve another subject of the same tenant");
        assertEquals(1, governor.inflight(ResourceKey.runPrincipal(PRINCIPAL_A)));
        assertEquals(1, governor.inflight(ResourceKey.runPrincipal(PRINCIPAL_B)));
        assertEquals(2, governor.inflight(ResourceKey.run(WORKSPACE)));
    }
    @Test
    void switchingThePrincipalLayerOffAdmitsTheSecondRunProvingWhichLayerRefused() {
        ResourceGovernor unlimitedPrincipal = governorWith(16, null);
        unlimitedPrincipal.acquireRun(WORKSPACE, PRINCIPAL_A);
        assertNotNull(unlimitedPrincipal.acquireRun(WORKSPACE, PRINCIPAL_A),
                "with the principal ceiling absent the same second run is admitted");
        assertTrue(!unlimitedPrincipal.principalRunLimit().hasInflightCeiling(),
                "the seam really produced an unlimited principal layer");
    }
    @Test
    void theWorkspaceLayerIsJudgedFirst() {
        ResourceGovernor governor = governorWith(1, 1);
        governor.acquireRun(WORKSPACE, PRINCIPAL_A);
        ResourceExhaustedException refused = assertThrows(ResourceExhaustedException.class,
                () -> governor.acquireRun(WORKSPACE, PRINCIPAL_B));
        assertEquals("run:" + WORKSPACE, refused.getScope(),
                "workspace is judged first, so a different principal still sees the workspace refusal");
    }
    @Test
    void aRefusedPrincipalRunLeavesNoHalfLease() {
        ResourceGovernor governor = governorWith(16, 1);
        governor.acquireRun(WORKSPACE, PRINCIPAL_A);
        int workspaceBefore = governor.inflight(ResourceKey.run(WORKSPACE));
        int principalBefore = governor.inflight(ResourceKey.runPrincipal(PRINCIPAL_A));
        assertThrows(ResourceExhaustedException.class, () -> governor.acquireRun(WORKSPACE, PRINCIPAL_A));
        assertEquals(workspaceBefore, governor.inflight(ResourceKey.run(WORKSPACE)),
                "the workspace lease borrowed by the refused call must be released (no half lease)");
        assertEquals(principalBefore, governor.inflight(ResourceKey.runPrincipal(PRINCIPAL_A)),
                "the refused principal never got a slot");
    }
    @Test
    void theTerminalOwnerReleasesBothLayers() {
        ResourceGovernor governor = governorWith(16, 1);
        ResourceGovernor.RunAdmission admission = governor.acquireRun(WORKSPACE, PRINCIPAL_A);
        governor.bindToRun("run-principal-1", admission.leases());
        assertEquals(1, governor.inflight(ResourceKey.run(WORKSPACE)));
        assertEquals(1, governor.inflight(ResourceKey.runPrincipal(PRINCIPAL_A)));
        governor.releaseRun("run-principal-1");
        assertEquals(0, governor.inflight(ResourceKey.run(WORKSPACE)), "workspace slot freed");
        assertEquals(0, governor.inflight(ResourceKey.runPrincipal(PRINCIPAL_A)), "principal slot freed");
        assertNotNull(governor.acquireRun(WORKSPACE, PRINCIPAL_A), "the next run fits again");
    }
    @Test
    void anUnsetOrNonPositivePrincipalCeilingFallsBackToTheDefaultInsteadOfBecomingUnlimited() {
        ResourceGovernor viaSpringSeam = new ResourceGovernor(16, 0, 21_600);
        assertEquals(ResourceGovernor.DEFAULT_PRINCIPAL_RUN_MAX_INFLIGHT,
                viaSpringSeam.principalRunLimit().maxInflight(),
                "a non-positive configuration falls back to the finite default");
        assertTrue(viaSpringSeam.principalRunLimit().hasInflightCeiling(),
                "null-ish configuration must not disable the ceiling");
        int ceiling = ResourceGovernor.DEFAULT_PRINCIPAL_RUN_MAX_INFLIGHT;
        for (int i = 0; i < ceiling; i++) {
            assertNotNull(viaSpringSeam.acquireRun(WORKSPACE, PRINCIPAL_A), "run " + (i + 1) + " fits");
        }
        assertThrows(ResourceExhaustedException.class,
                () -> viaSpringSeam.acquireRun(WORKSPACE, PRINCIPAL_A),
                "the default ceiling is enforced, not decorative");
    }
    @Test
    void aBlankPrincipalIsNotSkippedButSharesOneExplicitBucket() {
        ResourceGovernor governor = governorWith(16, 1);
        governor.acquireRun(WORKSPACE, "   ");
        ResourceExhaustedException refused = assertThrows(ResourceExhaustedException.class,
                () -> governor.acquireRun(WORKSPACE, null));
        assertEquals("run:principal:unattributed", refused.getScope(),
                "an unset principal lands in one explicit shared bucket instead of skipping admission");
        assertNotEquals("run:" + WORKSPACE, refused.getScope());
    }
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-27T00:00:00Z");
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }
        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
        @Override
        public Instant instant() {
            return now;
        }
    }
}
