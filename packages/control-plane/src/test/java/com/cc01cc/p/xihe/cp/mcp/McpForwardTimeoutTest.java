package com.cc01cc.p.xihe.cp.mcp;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("h2")
class McpForwardTimeoutTest {

    @Autowired
    private McpProxyController controller;

    private long forwardTimeout() throws Exception {
        // The bound is a public contract method; reading the field by name broke when the
        // @Value field was renamed to forwardTimeoutSeconds. The method is the stable seam.
        return ((McpProxyController) org.springframework.test.util.AopTestUtils
                .getUltimateTargetObject(controller)).forwardTimeoutS();
    }

    @Test
    void forwardTimeoutDefaultsTo30() throws Exception {
        // PLAN-301 M1: forward-hop timeout defaults to 30s and is
        // independently configurable via xihe.mcp.forward-timeout-s.
        assertThat(forwardTimeout()).isEqualTo(30L);
    }

    @Test
    void forwardTimeoutIsNonZero() throws Exception {
        // fail-closed sanity: the bound exists (never an unbounded wait).
        assertThat(forwardTimeout()).isGreaterThan(0L);
    }
}
