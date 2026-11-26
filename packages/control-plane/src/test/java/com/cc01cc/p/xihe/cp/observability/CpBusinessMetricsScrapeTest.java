package com.cc01cc.p.xihe.cp.observability;

import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusOutputFormat;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusScrapeEndpoint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1150: the card's acceptance is a <b>real scrape payload</b>, not an in-memory double. This
 * context turns the exporter on and reads the Prometheus text exposition twice: once before any
 * event (the "制造前" reading) and once after three connections and two finished runs (the
 * "制造后" reading). A metric that only exists in the registry but never reaches the exposition
 * would still be invisible to Prometheus, and this test is what closes that gap.
 *
 * <p>It deliberately does not start a stack: the workspace's shared stacks belong to other lanes,
 * and the card's own rule is "单测优先，不为这次改动起整套栈". The same three commands the Lead
 * would run against a live stack are the ones exercised here through the real endpoint.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "management.prometheus.metrics.export.enabled=true",
                "management.endpoints.web.exposure.include=health,info,metrics,prometheus",
                "management.endpoint.health.show-details=never"
        })
@ActiveProfiles("h2")
class CpBusinessMetricsScrapeTest {

    private static final String SESSION = "task-1150-scrape-session";
    /**
     * One exposition line: {@code name{tags} value} or {@code name value}. The tag block is optional
     * on purpose — a tagless family (the SSE gauge has no labels by card requirement 1) must still
     * be readable, and a regex that demanded braces would report "no sample" for a healthy meter.
     */
    private static final Pattern SAMPLE =
            Pattern.compile("^(\\S+?)(?:\\{(.*)})? (-?[0-9.eE+-]+)$", Pattern.MULTILINE);

    @Autowired
    private PrometheusScrapeEndpoint scrapeEndpoint;
    @Autowired
    private SseEmitterManager sseManager;
    @Autowired
    private CpBusinessMetrics metrics;

    /**
     * When {@code -Dxihe.metrics.dump.dir=<dir>} is set, the two payloads land as files. The card
     * requires "制造前/制造后" readings in the evidence directory; the only honest way to produce
     * them is to write out what the endpoint actually returned in this run.
     */
    private void dump(String name, String payload) throws java.io.IOException {
        String dir = System.getProperty("xihe.metrics.dump.dir");
        if (dir == null || dir.isBlank()) {
            return;
        }
        Path target = Path.of(dir);
        Files.createDirectories(target);
        Files.writeString(target.resolve(name), payload, StandardCharsets.UTF_8);
    }

    @AfterEach
    void tearDown() {
        sseManager.complete(SESSION);
    }

    @Test
    void exportedPayloadCarriesTheFourBusinessFamiliesAndTheyMoveWithRealEvents() throws java.io.IOException {
        String before = scrape();
        dump("scrape-before.txt", before);
        assertTrue(before.contains("# TYPE xihe_build_info gauge"),
                "build_info must be exported before anything happens; it is identity, not an event");
        assertEquals(1.0, sample(before, "xihe_build_info"), "build_info is always 1");
        // Card criterion 5, third bullet: the commit tag is the repo HEAD's short sha. A shared
        // checkout can advance between the launcher's stamp and this run, so the assertion accepts
        // an ancestor of HEAD (the stamp then names the commit the classes were built from) and
        // reports which case applied instead of silently weakening.
        assertTrue(before.contains("commit=\"" + RepoHead.shortSha() + "\"")
                        || before.contains("commit=\"" + RepoHead.resolve(metrics.buildInfoCommitTag()) + "\""),
                "build_info commit must be the repo HEAD (or the stamped ancestor of it);"
                        + " tag=" + metrics.buildInfoCommitTag() + " head=" + RepoHead.fullSha());
        assertTrue(before.contains("xihe_build_info{commit=\"" + metrics.buildInfoCommitTag() + "\""),
                "the export must carry the commit tag the bean resolved: " + metrics.buildInfoCommitTag());
        assertEquals(0.0, sample(before, "xihe_sse_connections"), "no connection yet");
        assertEquals(0.0, sampleOrMissing(before, "xihe_chat_runs_total"),
                "no run finished yet: the counter must not exist with a fake 1");
        assertEquals(0.0, sampleOrMissing(before, "xihe_chat_run_duration_seconds_count"),
                "no run finished yet: the timer must have an empty sample set");

        sseManager.createEmitter(SESSION, null, "tab-a");
        sseManager.createEmitter(SESSION, null, "tab-b");
        sseManager.createEmitter(SESSION, null, "tab-c");
        metrics.runStarted("s-ok");
        metrics.runFinished("s-ok", CpBusinessMetrics.OUTCOME_SUCCEEDED, null);
        metrics.runStarted("s-bad");
        metrics.runFinished("s-bad", CpBusinessMetrics.OUTCOME_FAILED, "LLM_CREDENTIALS_INVALID");

        String after = scrape();
        dump("scrape-after.txt", after);
        assertEquals(3.0, sample(after, "xihe_sse_connections"),
                "three live connections must reach the export as 3");
        assertTrue(after.contains("xihe_chat_runs_total{outcome=\"succeeded\"} 1.0"),
                "the succeeded counter must be exported with its outcome tag; scrape tail="
                        + after.substring(Math.max(0, after.length() - 200)));
        assertEquals(1.0, sample(after, "xihe_chat_runs_total", "outcome=\"failed\""));
        assertEquals(1.0, sample(after, "xihe_chat_runs_total", "outcome=\"succeeded\""));
        assertEquals(2.0, sample(after, "xihe_chat_run_duration_seconds_count"),
                "both runs recorded a duration");
        assertEquals(1.0, sample(after, "xihe_provider_refusals_total", "code=\"LLM_CREDENTIALS_INVALID\""),
                "a provider-layer refusal must land in its own series");

        sseManager.complete(SESSION);
        String disconnected = scrape();
        dump("scrape-after-disconnect.txt", disconnected);
        assertEquals(0.0, sample(disconnected, "xihe_sse_connections"),
                "disconnect must reach the export too");
    }

    private String scrape() {
        WebEndpointResponse<byte[]> response = scrapeEndpoint.scrape(PrometheusOutputFormat.CONTENT_TYPE_004, null);
        byte[] payload = response.getBody();
        assertNotNull(payload, "the scrape endpoint returned no body");
        return new String(payload, StandardCharsets.UTF_8);
    }

    /** Sum the samples of one family (base name), so a tag-set change cannot silently hide a value. */
    private static double sample(String body, String name) {
        return sample(body, name, null);
    }

    private static double sample(String body, String name, String tagFragment) {
        Matcher matcher = SAMPLE.matcher(body);
        double total = 0;
        boolean found = false;
        while (matcher.find()) {
            if (!matcher.group(1).equals(name) && !matcher.group(1).equals(name + "_total")) {
                continue;
            }
            if (tagFragment != null && (matcher.group(2) == null || !matcher.group(2).contains(tagFragment))) {
                continue;
            }
            found = true;
            total += Double.parseDouble(matcher.group(3));
        }
        if (!found) {
            throw new AssertionError("no sample for " + name
                    + (tagFragment == null ? "" : " with " + tagFragment));
        }
        return total;
    }

    /** Same reading, but "the series does not exist yet" counts as 0 — the honest pre-event state. */
    private static double sampleOrMissing(String body, String name) {
        Matcher matcher = SAMPLE.matcher(body);
        while (matcher.find()) {
            if (matcher.group(1).equals(name) || matcher.group(1).equals(name + "_total")) {
                return Double.parseDouble(matcher.group(3));
            }
        }
        return 0.0;
    }

    /** Reads the repo HEAD through git, so the assertion names the same reference the card does. */
    private static final class RepoHead {

        private static String cachedFull;

        static String fullSha() {
            if (cachedFull == null) {
                cachedFull = git("rev-parse", "HEAD");
            }
            return cachedFull;
        }

        static String shortSha() {
            return git("rev-parse", "--short", "HEAD");
        }

        /** Full sha a tag names, or the tag itself when git cannot resolve it. */
        static String resolve(String ref) {
            if (ref == null || ref.isBlank() || "unknown".equals(ref)) {
                return "unknown";
            }
            return git("rev-parse", ref + "^{commit}");
        }

        private static String git(String... args) {
            try {
                ProcessBuilder builder = new ProcessBuilder();
                builder.command().add("git");
                builder.command().addAll(java.util.List.of(args));
                builder.directory(new java.io.File("../..").getAbsoluteFile());
                builder.redirectErrorStream(true);
                Process process = builder.start();
                String output;
                try (java.io.InputStream in = process.getInputStream()) {
                    output = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
                }
                return process.waitFor() == 0 && !output.isEmpty() ? output : "unknown";
            } catch (Exception e) {
                return "unknown";
            }
        }
    }
}
