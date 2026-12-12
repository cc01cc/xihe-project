package com.cc01cc.p.xihe.cp.plugin.records;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class PluginRecordsLimits {
    static final int HARD_MAX_DOCS = 200_000;
    static final int HARD_DOC_BYTES_MAX = 1_048_576;
    static final int HARD_STATEMENT_TIMEOUT_MS = 60_000;
    static final int MAX_PAGE_LIMIT = 200;
    static final int DEFAULT_PAGE_LIMIT = MAX_PAGE_LIMIT;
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
    private static int requireWithin(String name, int value, int hardCap) {
        if (value < 1 || value > hardCap) {
            throw new IllegalStateException(
                    "PLAN-0691: " + name + "=" + value + " is outside 1.." + hardCap
                            + " (spec/data-plane.md §2 hard cap); fix the deployment env, "
                            + "the hard cap is frozen until M2 review");
        }
        return value;
    }
    public int maxDocs() {
        return maxDocs;
    }
    public int docBytesMax() {
        return docBytesMax;
    }
    public int statementTimeoutMs() {
        return statementTimeoutMs;
    }
    public PluginRecordsLimits withStatementTimeoutMs(int millis) {
        return new PluginRecordsLimits(maxDocs, docBytesMax, millis);
    }
}
