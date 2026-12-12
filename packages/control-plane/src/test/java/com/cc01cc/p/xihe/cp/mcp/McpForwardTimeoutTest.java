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
        return ((McpProxyController) org.springframework.test.util.AopTestUtils
                .getUltimateTargetObject(controller)).forwardTimeoutS();
    }
    @Test
    void forwardTimeoutDefaultsTo30() throws Exception {
        assertThat(forwardTimeout()).isEqualTo(30L);
    }
    @Test
    void forwardTimeoutIsNonZero() throws Exception {
        assertThat(forwardTimeout()).isGreaterThan(0L);
    }
}
