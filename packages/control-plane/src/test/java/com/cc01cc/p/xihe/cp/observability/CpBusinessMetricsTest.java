package com.cc01cc.p.xihe.cp.observability;

import com.cc01cc.p.xihe.cp.status.BuildVersion;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * task-1150 criterion 5: every metric must be proven to move with a real event, and to stay put
 * without one. Three failure shapes are covered explicitly, because each of them reads as green:
 *
 * <ol>
 *   <li>a gauge whose subject is collected (the {@code ChatQueueDepthMetrics} lesson);</li>
 *   <li>a counter registered but never incremented (constant zero);</li>
 *   <li>a counter incremented at registration instead of at the event (constant one).</li>
 * </ol>
 */
class CpBusinessMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private CpBusinessMetrics metrics() {
        return metrics("abcdef1");
    }

    private CpBusinessMetrics metrics(String stamp) {
        return new CpBusinessMetrics(registry, new MockEnvironment(), new BuildVersion(), () -> stamp);
    }

    @Test
    void outcomeCountersStartAtZeroAndOnlyMoveOnTheTerminalReading() {
        CpBusinessMetrics metrics = metrics();
        assertEquals(0.0, counter("succeeded"), "nothing registered a succeeded run yet");

        metrics.runStarted("run-1");
        assertEquals(0.0, counter("succeeded"), "starting a run must not count it as finished");

        metrics.runFinished("run-1", CpBusinessMetrics.OUTCOME_SUCCEEDED, null);
        assertEquals(1.0, counter("succeeded"));
        assertEquals(0.0, counter("failed"), "the other outcome keeps its own zero");
        assertEquals(1L, metrics.runDuration().count(), "the duration of the one run was recorded");

        metrics.runStarted("run-2");
        metrics.runFinished("run-2", CpBusinessMetrics.OUTCOME_FAILED, "CHAT_EXECUTION_FAILED");
        assertEquals(1.0, counter("failed"));
        assertEquals(1.0, counter("succeeded"), "a failure must not move the success counter");
        assertEquals(2L, metrics.runDuration().count());
    }

    @Test
    void rejectionNeverCountsAsARunThatStarted() {
        CpBusinessMetrics metrics = metrics();
        metrics.runRejected("run-r", "SSE_SUBSCRIPTION_REQUIRED");
        assertEquals(1.0, counter(CpBusinessMetrics.OUTCOME_REJECTED));
        assertEquals(0.0, counter("failed"));
        assertEquals(0L, metrics.runDuration().count(),
                "a run refused before the worker has no wall clock to report");
    }

    @Test
    void onlyProviderLayerCodesReachTheRefusalCounter() {
        CpBusinessMetrics metrics = metrics();
        metrics.runFinished("run-1", CpBusinessMetrics.OUTCOME_FAILED, "LLM_CREDENTIALS_INVALID");
        assertEquals(1.0, registry.get(CpBusinessMetrics.PROVIDER_REFUSALS)
                .tag("code", "LLM_CREDENTIALS_INVALID").counter().count());

        metrics.runFinished("run-2", CpBusinessMetrics.OUTCOME_FAILED, "CHAT_EXECUTION_FAILED");
        // A non-provider code must not create a series at all (a zero-valued series would also hide
        // "this tag exists but nothing ever lands here"); absence is the assertion.
        assertNull(registry.find(CpBusinessMetrics.PROVIDER_REFUSALS)
                .tag("code", "CHAT_EXECUTION_FAILED").counter(),
                "an Agent/CP failure is not a provider refusal, so no such tag may exist");
        assertEquals(1.0, registry.get(CpBusinessMetrics.PROVIDER_REFUSALS)
                .tag("code", "LLM_CREDENTIALS_INVALID").counter().count(),
                "the previous refusal keeps its own count");
    }

    /**
     * Card criterion 5, third bullet: {@code xihe_build_info}'s commit is the repo HEAD's short
     * sha. The stamp is the only source the class reads (never {@code git rev-parse}), so the
     * assertion is about the tag the meter was registered with — and the test's own stamp is the
     * value the launcher would have written.
     */
    @Test
    void buildInfoIsOneAndNamesTheCommitTag() {
        CpBusinessMetrics metrics = metrics("abcdef1");
        assertEquals("abcdef1", metrics.buildInfoCommitTag());
        Gauge buildInfo = registry.get(CpBusinessMetrics.BUILD_INFO).tag("commit", "abcdef1").gauge();
        assertEquals(1.0, buildInfo.value(), "build_info is an info gauge: always 1");
        assertEquals("abcdef1", buildInfo.getId().getTag("commit"),
                "the commit tag is the stamp the launcher wrote — the same file cpBuild reads");
    }

    @Test
    void commitResolutionPrefersTheStampAndNeverInventsASha() {
        MockEnvironment env = new MockEnvironment().withProperty("XIHE_BUILD_COMMIT", "abcdef1234");
        assertEquals("abcdef1234", CpBusinessMetrics.resolveCommit(env, () -> null),
                "with no stamp on the classpath the injected env is the same fact");
        assertEquals("0123456789", CpBusinessMetrics.resolveCommit(env, () -> " 0123456789 "),
                "the on-disk stamp wins and is trimmed");
        assertEquals(CpBusinessMetrics.UNKNOWN,
                CpBusinessMetrics.resolveCommit(new MockEnvironment(), () -> null),
                "no source at all is `unknown`, never a made-up sha");
        assertEquals(CpBusinessMetrics.UNKNOWN,
                CpBusinessMetrics.resolveCommit(
                        new MockEnvironment().withProperty("XIHE_BUILD_COMMIT", "not-a-sha"), () -> null),
                "a non-sha value must not pass the format gate");
    }

    private double counter(String outcome) {
        Counter counter = registry.find(CpBusinessMetrics.RUNS).tag("outcome", outcome).counter();
        return counter == null ? 0.0 : counter.count();
    }
}
