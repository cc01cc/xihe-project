package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentServiceEndpointMatcherTest {

    private final AgentServiceEndpointMatcher matcher = new AgentServiceEndpointMatcher();

    @Test
    void allowsOnlyGetEffectiveConfig() {
        assertTrue(matcher.matches("GET", "/internal/v1/config/effective/model-config"));
        assertTrue(matcher.matches("get", "/internal/v1/config/effective/agent-profile"));
        assertFalse(matcher.matches("POST", "/internal/v1/config/effective/model-config"));
        assertFalse(matcher.matches("GET", "/internal/v1/config/effective"));
        assertFalse(matcher.matches("GET",
                "/internal/v1/config/effective/model-config/extra"));
        assertFalse(matcher.matches("GET", "/internal/v1/config/instance/logging"));
        assertFalse(matcher.matches("GET", "/api/v1/config/logging"));
    }
}
