package com.cc01cc.p.xihe.cp.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * M1b (task-1150): the CP business readings that already existed as facts but had no number.
 *
 * <p>Before this class CP published only two gauges ({@code xihe.chat.queue.depth},
 * {@code xihe.audit.fail_open.*}) — no success/failure count and no latency distribution, so
 * "the service is up but every run fails" and "runs are slow" were both unreadable. Health
 * ({@code GET /api/v1/status}) cannot answer either: it is a pull-style liveness aggregate,
 * not a metric pipeline (that would show "green" while p95 sits at nine seconds).</p>
 *
 * <p><b>Emit-point discipline</b> (card requirement 4): CP only counts what CP itself sees as the
 * entry point. Provider step latency belongs to Agent ({@code task-1151}) and tool execution to
 * Runtime; nothing here duplicates their clocks.</p>
 *
 * <p><b>Vocabulary</b> is the CP stable-event table in {@code DEV-004 §6.3} — the metric names are
 * the same facts one-for-one ({@code chat_run_finished} / {@code chat_run_failed} /
 * {@code chat_sse_rejected}), not a second glossary.</p>
 *
 * <p>Fields keep strong references to the meters (same reason as the queue-depth gauge now
 * owned by {@code status.RequestQueue}): a meter nobody holds must not become unreadable.</p>
 *
 * <p>task-1744 (D-1997 §6): the {@code build_info} version tag no longer reads through the
 * {@code status} application slice. This facility reads the two classpath stamps itself, so
 * observability registers business readings without importing a business service.</p>
 */
@Component
public class CpBusinessMetrics {

    // `xihe_sse_connections` is deliberately NOT declared here: the meter is registered by
    // SseEmitterManager (the chat slice owns that number), which keeps this slice free of an
    // `observability -> chat` edge. See SseEmitterManager.registerMetrics.
    /** Counter {@code xihe_chat_runs_total} (Micrometer appends {@code _total}). */
    public static final String RUNS = "xihe.chat.runs";
    /** Timer {@code xihe_chat_run_duration_seconds} (base unit seconds). */
    public static final String RUN_DURATION = "xihe.chat.run.duration";
    /** Counter {@code xihe_provider_refusals_total}. */
    public static final String PROVIDER_REFUSALS = "xihe.provider.refusals";
    /** Gauge {@code xihe_build_info} — always 1; identity lives in the tags. */
    public static final String BUILD_INFO = "xihe.build.info";

    public static final String OUTCOME_SUCCEEDED = "succeeded";
    public static final String OUTCOME_FAILED = "failed";
    public static final String OUTCOME_REJECTED = "rejected";
    public static final Set<String> OUTCOMES = Set.of(OUTCOME_SUCCEEDED, OUTCOME_FAILED, OUTCOME_REJECTED);

    /** The launcher's stamp — the same file {@code scripts/lib/cp-build-info.mjs} (cpBuild) reads. */
    static final String BUILD_INFO_RESOURCE = "/META-INF/build-info.properties";
    /** The Maven-filtered module stamp; {@code status.BuildVersion} reads the same file. */
    static final String POM_PROPERTIES_RESOURCE =
            "/META-INF/maven/com.cc01cc.p.xihe/control-plane/pom.properties";
    /** Same acceptance as the three module readers (7–40 hex): shape check, never a derived sha. */
    private static final Pattern COMMIT = Pattern.compile("^[0-9a-fA-F]{7,40}$");
    static final String UNKNOWN = "unknown";

    private final MeterRegistry registry;
    /**
     * Strong reference to the {@code build_info} subject. Micrometer keeps a gauge's subject through
     * a {@code WeakReference}: an inline {@code new AtomicLong(1)} would be collected at the next GC
     * and the series would read {@code NaN} — the silent-zero shape {@code status.ChatQueueDepthMetrics}
     * documents. (The SSE gauge lives in {@code SseEmitterManager} for slice reasons; it holds its
     * own subject the same way.)
     */
    private final Timer runDuration;
    private final Map<String, Counter> runsByOutcome = new ConcurrentHashMap<>();
    private final Map<String, Counter> refusalsByCode = new ConcurrentHashMap<>();
    /** runId → start nanos; removed on the terminal reading so it cannot leak. */
    private final Map<String, Long> runStarts = new ConcurrentHashMap<>();
    private final AtomicLong buildInfoGauge = new AtomicLong(1L);
    private final String buildInfoCommit;

    @Autowired
    public CpBusinessMetrics(MeterRegistry registry, Environment environment) {
        this(registry, environment, CpBusinessMetrics::stampCommit, CpBusinessMetrics::stampVersion);
    }

    CpBusinessMetrics(MeterRegistry registry, Environment environment,
            Supplier<String> stamp, Supplier<String> versionStamp) {
        this.registry = registry;
        this.runDuration = Timer.builder(RUN_DURATION)
                .description("Wall clock of one CP chat run, worker start to terminal")
                .register(registry);
        this.buildInfoCommit = resolveCommit(environment, stamp);
        Gauge.builder(BUILD_INFO, buildInfoGauge, AtomicLong::doubleValue)
                .description("Always 1; the commit/version labels are the payload")
                .tag("commit", buildInfoCommit)
                .tag("version", normalizeVersion(versionStamp == null ? null : versionStamp.get()))
                .register(registry);
    }

    public Timer runDuration() {
        return runDuration;
    }

    /** One run entered the worker (the only point that can start a duration clock). */
    public void runStarted(String runId) {
        if (runId != null) {
            runStarts.putIfAbsent(runId, System.nanoTime());
        }
    }

    /**
     * Terminal reading: outcome counter +1 and, when this run was seen entering the worker, its
     * duration.
     *
     * <p>The caller owns exactly-once: {@link ChatController}'s worker records in its single
     * {@code finally} block, so a run cannot be counted twice by two competing error paths. The
     * start entry is only a clock, and it is removed either way — a run that never started here
     * (parked then dropped) still counts, it just has no duration to report.</p>
     */
    public void runFinished(String runId, String outcome, String errorCode) {
        if (outcome == null || !OUTCOMES.contains(outcome) || outcome.equals(OUTCOME_REJECTED)) {
            // Rejections never entered the worker: runRejected() owns them.
            return;
        }
        Long startedAt = runId == null ? null : runStarts.remove(runId);
        runsByOutcome.computeIfAbsent(outcome, key -> Counter
                .builder(RUNS)
                .description("CP chat runs by terminal outcome")
                .tag("outcome", key)
                .register(registry)).increment();
        if (startedAt != null) {
            runDuration.record(Duration.ofNanos(System.nanoTime() - startedAt));
        }
        providerRefused(errorCode);
    }

    /**
     * CP refused this run before it reached the Agent ({@code chat_run_rejected} /
     * {@code chat_sse_rejected}): +1 on {@code rejected}, a dropped clock (the run never ran), and
     * {@code provider_refusals{code}} when the refusal is a model-provider code.
     */
    public void runRejected(String runId, String errorCode) {
        if (runId != null) {
            runStarts.remove(runId);
        }
        runsByOutcome.computeIfAbsent(OUTCOME_REJECTED, key -> Counter
                .builder(RUNS)
                .description("CP chat runs by terminal outcome")
                .tag("outcome", key)
                .register(registry)).increment();
        providerRefused(errorCode);
    }

    /** A run that never reached a terminal (parked, orphaned, cancelled) must not leave a clock. */
    public void discard(String runId) {
        if (runId != null) {
            runStarts.remove(runId);
        }
    }

    /**
     * A model-provider refusal CP observed on its own wire ({@code LLM_*} terminal codes from the
     * Agent). Only the terminal path calls this, so one refusal is one increment — CP never
     * duplicates the provider step.
     */
    public void providerRefused(String code) {
        if (code == null || code.isBlank() || !code.startsWith("LLM_")) {
            return;
        }
        refusalsByCode.computeIfAbsent(code, key -> Counter
                .builder(PROVIDER_REFUSALS)
                .description("Provider-layer refusals CP saw as the run's terminal code")
                .tag("code", key)
                .register(registry)).increment();
    }

    /** Test/observability hook: the outcome counters created so far. */
    public Map<String, Counter> runsByOutcome() {
        return Map.copyOf(runsByOutcome);
    }

    /** The {@code commit} tag this meter was registered with (test/observability hook). */
    public String buildInfoCommitTag() {
        return buildInfoCommit;
    }

    /**
     * The build commit, from the single stamp the launcher writes
     * ({@code classes/META-INF/build-info.properties}, the file {@code cpBuild} reads on disk).
     * {@code XIHE_BUILD_COMMIT} is that same stamp travelling as env metadata (G12/BL-535), so it
     * is a fallback, not a second source. There is no {@code git rev-parse} path here on purpose:
     * one implementation of "which commit", never two that can disagree.
     */
    static String resolveCommit(Environment environment, Supplier<String> stamp) {
        String fromStamp = normalize(stamp == null ? null : stamp.get());
        if (fromStamp != null) {
            return fromStamp;
        }
        String fromEnv = normalize(environment == null ? null : environment.getProperty("XIHE_BUILD_COMMIT"));
        return fromEnv == null ? UNKNOWN : fromEnv;
    }

    static String stampCommit() {
        return readProperty(BUILD_INFO_RESOURCE, "commit");
    }

    /** The Maven-filtered version; a missing or unfiltered placeholder is honestly {@code unknown}. */
    static String stampVersion() {
        return readProperty(POM_PROPERTIES_RESOURCE, "version");
    }

    private static String readProperty(String resource, String key) {
        try (InputStream input = CpBusinessMetrics.class.getResourceAsStream(resource)) {
            if (input == null) {
                return null;
            }
            Properties properties = new Properties();
            properties.load(input);
            return properties.getProperty(key);
        } catch (IOException e) {
            return null;
        }
    }

    private static String normalizeVersion(String raw) {
        if (raw == null) {
            return UNKNOWN;
        }
        String value = raw.trim();
        return value.isEmpty() || value.startsWith("$") ? UNKNOWN : value;
    }

    private static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        return COMMIT.matcher(value).matches() ? value : null;
    }
}
