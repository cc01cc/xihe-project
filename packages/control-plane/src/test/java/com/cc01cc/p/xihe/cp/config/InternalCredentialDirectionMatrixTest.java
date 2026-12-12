package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InternalCredentialDirectionMatrixTest {
    @Test
    void runtimeTokenIsAcceptedOnlyOnInfrastructureCallbacks() {
        RuntimeInfraEndpointMatcher matcher = new RuntimeInfraEndpointMatcher();
        assertTrue(matcher.matches("GET", "/internal/v1/runtime/workspaces/w-1/execution-spec"));
        assertTrue(matcher.matches("POST", "/internal/v1/runtime/heartbeat"));
        assertTrue(matcher.matches("POST", "/internal/v1/oauth/token"));
        assertTrue(matcher.matches("POST", "/internal/v1/mcp/invocations/i-1/late-termination"));
        assertTrue(matcher.matches("POST", "/internal/v1/runtime/workspaces/w-1/events"));
        assertTrue(matcher.matches("POST", "/internal/v1/e2e/guidance-barrier/r-1/arm"));
        assertTrue(matcher.matches("GET", "/internal/v1/e2e/guidance-barrier/r-1/state"));
        assertFalse(matcher.matches("POST", "/internal/v1/agents/spawn"));
        assertFalse(matcher.matches("POST", "/internal/v1/context/s-1/events"));
        assertFalse(matcher.matches("POST", "/internal/v1/llm/dispatch"));
        assertFalse(matcher.matches("GET", "/internal/v1/queries/tier1/status"));
        assertFalse(matcher.matches("POST", "/api/v1/mcp"));
    }
    @Test
    void agentTokenIsAcceptedOnlyOnItsExactReadSurface() {
        AgentServiceEndpointMatcher matcher = new AgentServiceEndpointMatcher();
        assertTrue(matcher.matches("GET", "/internal/v1/config/effective/model-config"));
        assertTrue(matcher.matches("GET",
                "/internal/v1/audit/entries/chat_run/00000000-0000-0000-0000-000000000001"));
        assertFalse(matcher.matches("GET", "/internal/v1/agent/summarize"));
        assertFalse(matcher.matches("POST", "/internal/v1/agent/approval/respond"));
        assertFalse(matcher.matches("POST", "/internal/v1/agent/checkpoints"));
        assertFalse(matcher.matches("POST", "/internal/v1/runtime/heartbeat"));
        assertFalse(matcher.matches("GET", "/internal/v1/audit/entries"));
    }
    @Test
    void runScopedBusinessSurfaceIsNotAnInfrastructureCallback() {
        RuntimeInfraEndpointMatcher matcher = new RuntimeInfraEndpointMatcher();
        for (String path : new String[] {
                "/internal/v1/agent/checkpoints",
                "/internal/v1/agent/tool-audit/events",
                "/internal/v1/chat/runs/r-1/guidance/g-1/consume",
                "/internal/v1/attachments/a-1",
                "/internal/v1/harness/runs/r-1",
                "/internal/v1/llm/dispatch",
                "/internal/v1/queries/tier2/access",
                "/internal/v1/provider-leases/l-1",
                "/internal/v1/agents/spawn",
                "/internal/v1/context/s-1/snapshot",
        }) {
            assertFalse(matcher.matches("POST", path), path);
        }
    }
}
