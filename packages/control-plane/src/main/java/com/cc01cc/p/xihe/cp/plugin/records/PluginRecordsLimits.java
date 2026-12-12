package com.cc01cc.p.xihe.cp.plugin.records;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Plugin records quota / limit values.
 *
 * <p>Same contract as {@code PluginKvLimits}: the {@code HARD_*} constant is the ceiling, and
 * exceeding it is a startup failure rather than a runtime 429 ({@code env <= cap}, fail-fast).
 *
 * <p>The env variable is spelled out as the placeholder default because Spring's
 * {@code SystemEnvironmentPropertySource} maps {@code .} to {@code _} but not {@code -} to
 * {@code _}: {@code cp.plugin.records.max-docs} alone would never resolve
 * {@code XIHE_CP_PLUGIN_RECORDS_MAX_DOCS} (the placeholder form is prescribed).
 *
 * <p>The {@code statement_timeout} of 5s is the one number here that is not a plugin quota: it reuses
 * the existing {@code cp.lock-timeout-ms} (default 5000) instead of minting a new env name. The records
 * surface is the first plugin surface that runs caller-shaped SQL against {@code plugin_records}, so
 * it is the first one that has a use for the value; the KV surface has no consumer.
 */
@Component
public class PluginRecordsLimits {

    /** Hard cap for {@code records.maxDocs}: 50000 (default) / 200000 (hard). */
    static final int HARD_MAX_DOCS = 200_000;
    /** Hard cap for {@code records.docBytesMax}: 262144 (default) / 1048576 (hard). */
    static final int HARD_DOC_BYTES_MAX = 1_048_576;
    /**
     * Upper bound for {@code statement_timeout}. The value is 5s and has no documented hard cap; a
     * ceiling is needed anyway because an unbounded timeout would silently disable the 429 path it
     * exists for. 60000 ms mirrors the largest {@code limits.timeoutMs} a manifest may declare, so the
     * two "how long may a plugin run" numbers cannot contradict.
     */
    static final int HARD_STATEMENT_TIMEOUT_MS = 60_000;

    /**
     * Ceiling for one page ({@code limit ≤ 200}). Same number as the KV listing ceiling because both
     * are the same clause family; a different value would be a contract change, not a local constant.
     */
    static final int MAX_PAGE_LIMIT = 200;

    /** The contract gives a ceiling but no default; using the ceiling avoids inventing a second number. */
    static final int DEFAULT_PAGE_LIMIT = MAX_PAGE_LIMIT;

    /**
     * {@code in(...)} arity ceiling. Pages and documents are bounded, not the size of one filter, so
     * this is an implementation guard: an {@code in} list is expanded to one JDBC placeholder per
     * element, and an unbounded list would both blow the prepared-statement parameter budget and
     * defeat "no unbounded scan".
     */
    static final int MAX_IN_VALUES = 200;

    private final int maxDocs;
    private final int docBytesMax;
    private final int statementTimeoutMs;

    public PluginRecordsLimits(
            @Value("${cp.plugin.records.max-docs:${XIHE_CP_PLUGIN_RECORDS_MAX_DOCS:50000}}") int maxDocs,
            @Value("${cp.plugin.records.doc-bytes-max:${XIHE_CP_PLUGIN_RECORDS_DOC_BYTES_MAX:262144}}")
            int docBytesMax,
            @Value("${cp.lock-timeout-ms:${XIHE_CP_LOCK_TIMEOUT_MS:5000}}") int statementTimeoutMs) {
        this.maxDocs = requireWithin("cp.plugin.records.max-docs", maxDocs, HARD_MAX_DOCS);
        this.docBytesMax = requireWithin("cp.plugin.records.doc-bytes-max", docBytesMax,
                HARD_DOC_BYTES_MAX);
        this.statementTimeoutMs = requireWithin("cp.lock-timeout-ms", statementTimeoutMs,
                HARD_STATEMENT_TIMEOUT_MS);
    }

    /** {@code env <= cap} is checked at startup and fails fast when violated. */
    private static int requireWithin(String name, int value, int hardCap) {
        if (value < 1 || value > hardCap) {
            throw new IllegalStateException(
                    "PLAN-0691: " + name + "=" + value + " is outside 1.." + hardCap
                            + " (spec/data-plane.md §2 hard cap); fix the deployment env, "
                            + "the hard cap is frozen until M2 review");
        }
        return value;
    }

    /** Max documents per collection (counted per binding + collection). */
    public int maxDocs() {
        return maxDocs;
    }

    /** CP-side ceiling for one serialised document, before a manifest narrows it. */
    public int docBytesMax() {
        return docBytesMax;
    }

    /** {@code statement_timeout} applied to every records statement, in milliseconds. */
    public int statementTimeoutMs() {
        return statementTimeoutMs;
    }

    /**
     * A copy with a different statement timeout.
     *
     * <p>Exists so the timeout test can drive a real 57014 without patching a context-wide property
     * (and without waiting the production 5 s); production always uses the {@code @Value} path.
     */
    public PluginRecordsLimits withStatementTimeoutMs(int millis) {
        return new PluginRecordsLimits(maxDocs, docBytesMax, millis);
    }
}
