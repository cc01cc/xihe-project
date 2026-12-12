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

@Component
public class CpBusinessMetrics {
    public static final String RUNS = "xihe.chat.runs";
    public static final String RUN_DURATION = "xihe.chat.run.duration";
    public static final String PROVIDER_REFUSALS = "xihe.provider.refusals";
    public static final String BUILD_INFO = "xihe.build.info";
    public static final String OUTCOME_SUCCEEDED = "succeeded";
    public static final String OUTCOME_FAILED = "failed";
    public static final String OUTCOME_REJECTED = "rejected";
    public static final Set<String> OUTCOMES = Set.of(OUTCOME_SUCCEEDED, OUTCOME_FAILED, OUTCOME_REJECTED);
    static final String BUILD_INFO_RESOURCE = "/META-INF/build-info.properties";
    static final String POM_PROPERTIES_RESOURCE =
            "/META-INF/maven/com.cc01cc.p.xihe/control-plane/pom.properties";
    private static final Pattern COMMIT = Pattern.compile("^[0-9a-fA-F]{7,40}$");
    static final String UNKNOWN = "unknown";
    private final MeterRegistry registry;
    private final Timer runDuration;
    private final Map<String, Counter> runsByOutcome = new ConcurrentHashMap<>();
    private final Map<String, Counter> refusalsByCode = new ConcurrentHashMap<>();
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
    public void runStarted(String runId) {
        if (runId != null) {
            runStarts.putIfAbsent(runId, System.nanoTime());
        }
    }
    public void runFinished(String runId, String outcome, String errorCode) {
        if (outcome == null || !OUTCOMES.contains(outcome) || outcome.equals(OUTCOME_REJECTED)) {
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
    public void discard(String runId) {
        if (runId != null) {
            runStarts.remove(runId);
        }
    }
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
    public Map<String, Counter> runsByOutcome() {
        return Map.copyOf(runsByOutcome);
    }
    public String buildInfoCommitTag() {
        return buildInfoCommit;
    }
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
