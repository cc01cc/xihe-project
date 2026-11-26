package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.ResourceExhaustedException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1200: the workspace-scoped chat-run ceiling. Until this card, chat runs had no run-level
 * limit at all — {@code LimitSpec} is all-nullable and {@code null} means "never refuse" — so the
 * only ceiling was the credential lease (one connection / one model). These assertions pin the three
 * properties the controller relies on: the ceiling refuses with the same 429 shape as every other
 * governor refusal, it is scoped per workspace (one tenant filling its runs cannot starve another),
 * and the terminal owner frees the slot by run id.
 */
class ResourceGovernorRunAdmissionTest {

    private static final String WORKSPACE = "11111111-1111-4111-8111-111111111111";
    private static final String OTHER_WORKSPACE = "22222222-2222-4222-8222-222222222222";

    @Test
    void secondRunInTheSameWorkspaceIsRefusedWithTheGovernors429Shape() {
        ResourceGovernor governor = new ResourceGovernor(new MutableClock(), 1, Duration.ofMinutes(30));

        governor.acquireRun(WORKSPACE);

        ResourceExhaustedException refused = assertThrows(ResourceExhaustedException.class,
                () -> governor.acquireRun(WORKSPACE));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, refused.getStatus(), "429, never 503");
        assertEquals("RESOURCE_EXHAUSTED", refused.getCode());
        assertEquals("RUN", refused.getResourceKind());
        assertEquals("run:" + WORKSPACE, refused.getScope());
        assertTrue(refused.getRetryAfterSeconds() >= 1, "a retry hint is always present");
    }

    @Test
    void theCeilingIsPerWorkspaceSoATenantCannotStarveAnother() {
        ResourceGovernor governor = new ResourceGovernor(new MutableClock(), 1, Duration.ofMinutes(30));

        governor.acquireRun(WORKSPACE);

        assertNotNull(governor.acquireRun(OTHER_WORKSPACE),
                "a different workspace has its own bucket");
        assertEquals(1, governor.inflight(ResourceKey.run(WORKSPACE)));
        assertEquals(1, governor.inflight(ResourceKey.run(OTHER_WORKSPACE)));
    }

    @Test
    void aWorkspaceLessSessionUsesTheInstanceBucketInsteadOfSkippingAdmission() {
        ResourceGovernor governor = new ResourceGovernor(new MutableClock(), 1, Duration.ofMinutes(30));

        governor.acquireRun(null);

        ResourceExhaustedException refused = assertThrows(ResourceExhaustedException.class,
                () -> governor.acquireRun("   "));
        assertEquals("run:instance", refused.getScope());
    }

    @Test
    void theTerminalOwnerReleasesTheRunSlotById() {
        ResourceGovernor governor = new ResourceGovernor(new MutableClock(), 1, Duration.ofMinutes(30));
        ResourceGovernor.Lease lease = governor.acquireRun(WORKSPACE);
        governor.bindToRun("run-1", List.of(lease));
        assertEquals(1, governor.inflight(ResourceKey.run(WORKSPACE)));

        governor.releaseRun("run-1");

        assertEquals(0, governor.inflight(ResourceKey.run(WORKSPACE)),
                "the terminal path frees the ceiling for the next run");
        assertNotNull(governor.acquireRun(WORKSPACE));
    }

    @Test
    void anAbandonedRunSlotHealsAfterItsLeaseExpires() {
        MutableClock clock = new MutableClock();
        ResourceGovernor governor = new ResourceGovernor(clock, 1, Duration.ofMinutes(30));
        governor.acquireRun(WORKSPACE);

        clock.advance(Duration.ofMinutes(31));

        assertNotNull(governor.acquireRun(WORKSPACE),
                "a crashed worker must not exhaust the workspace forever");
    }

    @Test
    void aNonPositiveConfigurationMeansNoCeiling() {
        ResourceGovernor governor = new ResourceGovernor(new MutableClock(), 0, Duration.ofMinutes(30));
        for (int i = 0; i < 50; i++) {
            assertNotNull(governor.acquireRun(WORKSPACE));
        }
    }

    @Test
    void aRaisedCeilingAdmitsEveryRunUpToTheNewLimit() {
        ResourceGovernor governor = new ResourceGovernor(new MutableClock(), 2, Duration.ofMinutes(30));

        governor.acquireRun(WORKSPACE);
        governor.acquireRun(WORKSPACE);
        assertEquals(2, governor.inflight(ResourceKey.run(WORKSPACE)));

        ResourceExhaustedException refused = assertThrows(ResourceExhaustedException.class,
                () -> governor.acquireRun(WORKSPACE));
        assertEquals("run:" + WORKSPACE, refused.getScope());
        assertTrue(refused.getRetryAfterSeconds() >= 1,
                "the third run is refused with a retry hint, not admitted");
    }

    /** Deterministic clock so expiry assertions never sleep. */
    private static final class MutableClock extends Clock {

        private Instant now = Instant.parse("2026-11-26T00:00:00Z");

        private void advance(Duration duration) {
            now = now.plus(duration);
        }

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
