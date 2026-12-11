package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentServiceEndpointMatcherTest {

    private final AgentServiceEndpointMatcher matcher = new AgentServiceEndpointMatcher();

    @Test
    void allowsOnlyTheExactGetReadSurface() {
        assertTrue(matcher.matches("GET", "/internal/v1/config/effective/model-config"));
        assertTrue(matcher.matches("get", "/internal/v1/config/effective/agent-profile"));
        assertTrue(matcher.matches("GET",
                "/internal/v1/audit/entries/mcp_invocation/00000000-0000-0000-0000-000000000001"));
        assertFalse(matcher.matches("POST", "/internal/v1/config/effective/model-config"));
        assertFalse(matcher.matches("POST",
                "/internal/v1/audit/entries/mcp_invocation/00000000-0000-0000-0000-000000000001"));
        assertFalse(matcher.matches("GET", "/internal/v1/config/effective"));
        assertFalse(matcher.matches("GET",
                "/internal/v1/config/effective/model-config/extra"));
        assertFalse(matcher.matches("GET", "/internal/v1/audit/entries"));
        assertFalse(matcher.matches("GET",
                "/internal/v1/audit/entries/mcp_invocation/00000000-0000-0000-0000-000000000001/extra"));
        assertFalse(matcher.matches("GET", "/internal/v1/config/instance/logging"));
        assertFalse(matcher.matches("GET", "/api/v1/config/logging"));
    }
}
