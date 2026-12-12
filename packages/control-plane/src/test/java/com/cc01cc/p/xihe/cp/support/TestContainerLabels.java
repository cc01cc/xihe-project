package com.cc01cc.p.xihe.cp.support;

import java.util.Map;

public final class TestContainerLabels {
    public static final String RUN_ID_LABEL = "xihe.cp.test.run-id";
    private static final String RUN_ID_ENV = "XIHE_E2E_RUN_ID";
    private TestContainerLabels() {
    }
    public static Map<String, String> runId() {
        String runId = System.getenv(RUN_ID_ENV);
        if (runId == null || runId.isBlank()) {
            return Map.of();
        }
        return Map.of(RUN_ID_LABEL, runId);
    }
}
