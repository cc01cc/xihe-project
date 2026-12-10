package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuntimeInfraEndpointMatcherTest {

    private final RuntimeInfraEndpointMatcher matcher = new RuntimeInfraEndpointMatcher();

    @Test
    void allowsTheExactRuntimeInfrastructureSurface() {
        assertTrue(matcher.matches("GET",
                "/internal/v1/runtime/workspaces/ws-1/execution-spec"));
        assertTrue(matcher.matches("GET",
                "/internal/v1/workspaces/ws-1/stdio-servers"));
        assertTrue(matcher.matches("POST", "/internal/v1/oauth/token"));
        assertTrue(matcher.matches("POST", "/internal/v1/runtime/heartbeat"));
        assertTrue(matcher.matches("POST",
                "/internal/v1/mcp/invocations/inv-1/late-termination"));
        assertTrue(matcher.matches("POST",
                "/internal/v1/runtime/workspaces/ws-1/events"));
        assertTrue(matcher.matches("GET", "/internal/v1/channel"));
    }

    @Test
    void rejectsOtherRuntimePathsAndUserSurfaces() {
        assertFalse(matcher.matches("GET",
                "/internal/v1/runtime/workspaces/ws-1/status"));
        assertFalse(matcher.matches("POST",
                "/internal/v1/runtime/workspaces/ws-1/execution-spec"));
        assertFalse(matcher.matches("GET",
                "/internal/v1/runtime/workspaces/ws-1/events"));
        assertFalse(matcher.matches("GET",
                "/internal/v1/mcp/invocations/inv-1/late-termination"));
        assertFalse(matcher.matches("GET", "/internal/v1/credentials/rotation/status"));
        assertFalse(matcher.matches("POST", "/internal/v1/credentials/rotation/runs"));
        assertFalse(matcher.matches("GET", "/api/v1/admin/users"));
    }
}
