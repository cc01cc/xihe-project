package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.chat.AgentSpawnExecutionService;
import com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService;
import com.cc01cc.p.xihe.cp.chat.TeamTaskService;
import com.cc01cc.p.xihe.cp.credentials.CredentialLeaseService;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyDispatch;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyAttempt;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxySupport;
import com.cc01cc.p.xihe.cp.runtime.RuntimeCheckpointClient;
import com.cc01cc.p.xihe.cp.skill.SkillReadService;
import com.cc01cc.p.xihe.cp.timeout.ToolTimeoutPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ScratchpadDispatchTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final UUID RUN_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID PRINCIPAL_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final String CALL_BODY = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
            + "\"id\":1,\"params\":{\"name\":\"scratchpad_read\","
            + "\"arguments\":{\"notebookId\":\"n-1\"}}}";

    private final AuditLogger audit = mock(AuditLogger.class);
    private final ScratchpadService scratchpadService = mock(ScratchpadService.class);
    private final ChatRunStatusReadService chatRunStatusReadService =
            mock(ChatRunStatusReadService.class);
    private final McpProxyDispatch dispatch = new McpProxyDispatch(
            audit,
            MAPPER,
            chatRunStatusReadService,
            mock(AgentSpawnExecutionService.class),
            mock(CredentialLeaseService.class),
            mock(SkillReadService.class),
            mock(RuntimeCheckpointClient.class),
            mock(TeamTaskService.class),
            scratchpadService,
            new McpProxySupport(MAPPER, mock(com.cc01cc.p.xihe.cp.config.ConfigService.class),
                    new ToolTimeoutPolicy(), new MockEnvironment()));

    {
        dispatch.wire(mock(McpProxyAttempt.class));
    }

    @Test
    void malformedWorkspaceIsRejectedBeforeTheServiceIsCalled() throws Exception {
        when(chatRunStatusReadService.agentPrincipalIdByRunId(RUN_ID.toString()))
                .thenReturn(Optional.of(PRINCIPAL_ID));

        ResponseEntity<String> response = dispatch.dispatchCpOwnedScratchpad(
                CALL_BODY, runHeaders(), "session-1", null, "not-a-uuid", "scratchpad_read",
                Map.of("mode", "lines"), null, null);

        JsonNode root = MAPPER.readTree(response.getBody());
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertTrue(root.path("result").path("isError").asBoolean());
        assertEquals("INVALID_WORKSPACE_ID",
                root.path("result").path("structuredContent").path("code").asText());
        verify(scratchpadService, never()).runAgentTool(any(), any(), any(), anyMap());
    }

    @Test
    void missingRunContextIsRejectedBeforeTheServiceIsCalled() throws Exception {
        ResponseEntity<String> response = dispatch.dispatchCpOwnedScratchpad(
                CALL_BODY, new org.springframework.http.HttpHeaders(), "session-1", null,
                "66666666-6666-6666-6666-666666666666", "scratchpad_read",
                Map.of("mode", "lines"), null, null);

        JsonNode root = MAPPER.readTree(response.getBody());
        assertTrue(root.path("result").path("isError").asBoolean());
        assertEquals("RUN_CONTEXT_REQUIRED",
                root.path("result").path("structuredContent").path("code").asText());
        verify(scratchpadService, never()).runAgentTool(any(), any(), any(), anyMap());
    }

    @Test
    void malformedRunIdIsACodedBadRequestNotAnInternalFailure() throws Exception {
        var headers = new org.springframework.http.HttpHeaders();
        headers.set("X-Chat-Run-Id", "not-a-uuid");

        ResponseEntity<String> response = dispatch.dispatchCpOwnedScratchpad(
                CALL_BODY, headers, "session-1", null,
                "66666666-6666-6666-6666-666666666666", "scratchpad_read",
                Map.of("mode", "lines"), null, null);

        JsonNode root = MAPPER.readTree(response.getBody());
        assertTrue(root.path("result").path("isError").asBoolean());
        assertEquals("INVALID_RUN_CONTEXT",
                root.path("result").path("structuredContent").path("code").asText());
        verify(scratchpadService, never()).runAgentTool(any(), any(), any(), anyMap());
    }

    @Test
    void validWorkspaceDispatchesToTheOwnerScopedService() throws Exception {
        UUID workspace = UUID.fromString("33333333-3333-3333-3333-333333333333");
        when(chatRunStatusReadService.agentPrincipalIdByRunId(RUN_ID.toString()))
                .thenReturn(Optional.of(PRINCIPAL_ID));
        when(scratchpadService.runAgentTool(eq("scratchpad_read"), eq(PRINCIPAL_ID), eq(workspace),
                eq(Map.of("mode", "lines"))))
                .thenReturn(Map.of("id", "n-1", "text", "1\tvisible", "revision", 0L));

        ResponseEntity<String> response = dispatch.dispatchCpOwnedScratchpad(
                CALL_BODY, runHeaders(), "session-1", null, workspace.toString(), "scratchpad_read",
                Map.of("mode", "lines"), null, null);

        JsonNode structured = MAPPER.readTree(response.getBody())
                .path("result").path("structuredContent");
        assertFalse(MAPPER.readTree(response.getBody()).path("result").path("isError").asBoolean());
        assertEquals("1\tvisible", structured.path("text").asText());
        verify(scratchpadService).runAgentTool(eq("scratchpad_read"), eq(PRINCIPAL_ID), eq(workspace),
                eq(Map.of("mode", "lines")));
    }

    private static org.springframework.http.HttpHeaders runHeaders() {
        var headers = new org.springframework.http.HttpHeaders();
        headers.set("X-Chat-Run-Id", RUN_ID.toString());
        return headers;
    }
}
