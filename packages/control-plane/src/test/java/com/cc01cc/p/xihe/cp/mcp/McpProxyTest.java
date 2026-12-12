package com.cc01cc.p.xihe.cp.mcp;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import com.cc01cc.p.xihe.cp.chat.ChatSubmissionService;
import com.cc01cc.p.xihe.cp.credentials.CredentialTokenSubstitutionService;
import com.cc01cc.p.xihe.cp.util.CredentialTokenFormat;
import com.cc01cc.p.xihe.cp.policy.PolicyEffect;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.policy.PolicyLayer;
import com.cc01cc.p.xihe.cp.policy.PolicyVerdict;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.mockito.ArgumentCaptor;
import java.util.UUID;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class McpProxyTest extends McpProxyTestBase {
    @Test
    void safePreviewPreservesOriginalRequestTextAndRedactsOnlyCredentialTokens() {
        String body = "{\"params\":{\"arguments\":{\"token\":\"literal-user-data\"}}}";
        String preview = ReflectionTestUtils.invokeMethod(controller, "safePreview", body);
        assertEquals(body, preview);
        String token =
                "xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8";
        String tokenized = "{\"params\":{\"arguments\":{\"content\":\"" + token + "\"}}}";
        String redacted = ReflectionTestUtils.invokeMethod(controller, "safePreview", tokenized);
        assertFalse(redacted.contains(token));
        assertTrue(redacted.contains(CredentialTokenFormat.REDACTED));
    }

    @Test
    @SuppressWarnings("unchecked")
    void toolsListPublishesCpOwnedSpawnOnlyToInternalAgentClient() throws Exception {
        Object internal = internalAccessContext(TEST_WS_UUID, "user-1", null);
        Object internalSurface = ReflectionTestUtils.invokeMethod(
                controller, "populateSystemTools", TEST_WS_UUID, new HttpHeaders(), internal);
        var internalTools = (java.util.List<Map<String, Object>>)
                ReflectionTestUtils.invokeMethod(internalSurface, "tools");
        Map<String, Object> spawnTool = internalTools.stream()
                .filter(tool -> "spawn_agent".equals(tool.get("name")))
                .findFirst().orElseThrow();
        Map<String, Map<String, String>> cache = (Map<String, Map<String, String>>)
                ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        assertEquals("__cp__", cache.get(TEST_WS_UUID).get("spawn_agent"));
        Map<String, Object> schema = (Map<String, Object>) spawnTool.get("inputSchema");
        assertEquals(java.util.List.of("prompt"), schema.get("required"));
        assertEquals(Boolean.FALSE, schema.get("additionalProperties"));
        Object user = accessContext(TEST_WS_UUID, "user-1");
        Object userSurface = ReflectionTestUtils.invokeMethod(
                controller, "populateSystemTools", TEST_WS_UUID, new HttpHeaders(), user);
        var userTools = (java.util.List<Map<String, Object>>)
                ReflectionTestUtils.invokeMethod(userSurface, "tools");
        assertTrue(userTools.stream().noneMatch(tool -> "spawn_agent".equals(tool.get("name"))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void cpSpawnDefersOneShotApprovalConsumptionToChildTransaction() throws Exception {
        String runId = "11111111-1111-1111-1111-111111111111";
        String toolCallId = "33333333-3333-3333-3333-333333333333";
        String approvalId = "44444444-4444-4444-4444-444444444444";
        String sessionId = "55555555-5555-5555-5555-555555555555";
        String prompt = "spawn prompt";
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":7,"
                + "\"params\":{\"name\":\"spawn_agent\",\"arguments\":{\"prompt\":\""
                + prompt + "\"}}}";
        ChatSubmissionService.SpawnInvocation invocation = new ChatSubmissionService.SpawnInvocation(
                runId, toolCallId, sessionId, java.util.UUID.randomUUID(), "user-1",
                TEST_WS_UUID, "agent-1", "canonical-body");
        ChatSubmissionService.SpawnResult child = new ChatSubmissionService.SpawnResult(
                "66666666-6666-6666-6666-666666666666", "77777777-7777-7777-7777-777777777777",
                "agent-1", TEST_WS_UUID);
        when(requestRewriter.rewrite(eq("spawn_agent"), eq(body), eq(sessionId))).thenReturn(body);
        when(policyEngine.allowsByGrant(any(PolicyContext.class), eq("spawn_agent"), eq(body),
                eq(sessionId), eq("user-1"), eq(TEST_WS_UUID), anyBoolean(), anyList(),
                anyList(),
                any(), any(), any())).thenReturn(true);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("spawn_agent"), eq(body),
                eq(sessionId), isNull(), eq("user-1"), eq(TEST_WS_UUID), anyList(),
                any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, null, PolicyLayer.BUILTIN, "manual", "approval"));
        when(policyEngine.faceOf(any(PolicyContext.class), eq("spawn_agent")))
                .thenReturn(new ToolFaceRegistry.Face("SPAWN_AGENT", ToolShape.STRUCTURED));
        when(agentSpawnExecutionService.prepareMcpInvocation(eq(body), any(HttpHeaders.class),
                eq(sessionId), eq("user-1"), eq(TEST_WS_UUID))).thenReturn(invocation);
        when(agentSpawnExecutionService.execute(any(), any())).thenReturn(child);
        Map<String, Map<String, String>> cache = (Map<String, Map<String, String>>)
                ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of("spawn_agent", "__cp__")));
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", runId);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", toolCallId);
        headers.set("X-Xihe-Approval-Request-Id", approvalId);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, sessionId,
                internalAccessContext(TEST_WS_UUID, "user-1", sessionId));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        JsonNode result = objectMapper.readTree(response.getBody()).path("result");
        assertEquals("complete", result.path("resultType").asText());
        JsonNode structured = result.path("structuredContent");
        assertEquals(child.runId(), structured.path("runId").asText());
        assertEquals(2, structured.path("entityRefs").size());
        assertEquals("session", structured.path("entityRefs").get(0).path("kind").asText());
        assertEquals(child.sessionId(), structured.path("entityRefs").get(0).path("id").asText());
        assertEquals("run", structured.path("entityRefs").get(1).path("kind").asText());
        assertEquals(child.runId(), structured.path("entityRefs").get(1).path("id").asText());
        ArgumentCaptor<ChatSubmissionService.SpawnAuthorization> authorization =
                ArgumentCaptor.forClass(ChatSubmissionService.SpawnAuthorization.class);
        verify(agentSpawnExecutionService).execute(eq(invocation), authorization.capture());
        assertEquals(approvalId, authorization.getValue().approvalGrantId());
        verify(approvalService, never()).consumeApprovedGrant(anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());
        verify(approvalService, never()).tryReuseSessionGrant(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cpSpawnOverBudgetIsRefusedBeforeAnyApprovalRequestIsCreated() throws Exception {
        String runId = "11111111-1111-1111-1111-111111111111";
        String toolCallId = "33333333-3333-3333-3333-333333333333";
        String sessionId = "55555555-5555-5555-5555-555555555555";
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":9,"
                + "\"params\":{\"name\":\"spawn_agent\",\"arguments\":{\"prompt\":\"second spawn\"}}}";
        ChatSubmissionService.SpawnInvocation invocation = new ChatSubmissionService.SpawnInvocation(
                runId, toolCallId, sessionId, java.util.UUID.randomUUID(), "user-1",
                TEST_WS_UUID, "agent-1", "canonical-body");
        when(requestRewriter.rewrite(eq("spawn_agent"), eq(body), eq(sessionId))).thenReturn(body);
        when(policyEngine.allowsByGrant(any(PolicyContext.class), eq("spawn_agent"), eq(body),
                eq(sessionId), eq("user-1"), eq(TEST_WS_UUID), anyBoolean(), anyList(),
                anyList(),
                any(), any(), any())).thenReturn(true);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("spawn_agent"), eq(body),
                eq(sessionId), isNull(), eq("user-1"), eq(TEST_WS_UUID), anyList(),
                any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, null, PolicyLayer.BUILTIN, "manual", "approval"));
        when(policyEngine.faceOf(any(PolicyContext.class), eq("spawn_agent")))
                .thenReturn(new ToolFaceRegistry.Face("SPAWN_AGENT", ToolShape.STRUCTURED));
        when(agentSpawnExecutionService.prepareMcpInvocation(eq(body), any(HttpHeaders.class),
                eq(sessionId), eq("user-1"), eq(TEST_WS_UUID))).thenReturn(invocation);
        var auditContext = new com.cc01cc.p.xihe.cp.chat.DelegationRefusedException.DelegationAuditContext(
                "88888888-8888-8888-8888-888888888888", sessionId, runId, toolCallId, "agent-1");
        org.mockito.Mockito.doThrow(com.cc01cc.p.xihe.cp.chat.DelegationRefusedException.refused(
                        "count_exceeded", auditContext,
                        com.cc01cc.p.xihe.cp.chat.DelegationRefusedException.PHASE_PRECHECK,
                        1, 2, 1, 1))
                .when(delegationBudgetService).precheckBeforeApproval(sessionId, runId, toolCallId);
        Map<String, Map<String, String>> cache = (Map<String, Map<String, String>>)
                ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of("spawn_agent", "__cp__")));
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", runId);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", toolCallId);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, sessionId,
                internalAccessContext(TEST_WS_UUID, "user-1", sessionId));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        JsonNode result = objectMapper.readTree(response.getBody()).path("result");
        assertTrue(result.path("isError").asBoolean(), "a budget refusal is a coded tool error");
        assertEquals(com.cc01cc.p.xihe.cp.chat.ToolRefusalCodes.DELEGATION_LIMIT_EXCEEDED,
                result.path("structuredContent").path("code").asText());
        verify(approvalService, never()).recordGatePending(any(), any(), any(), any(), any(), any(), any());
        verify(agentSpawnExecutionService, never()).execute(any(), any());
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(auditLogger).recordDurableChange(eq("user-1"), eq(TEST_WS_UUID),
                eq("agent_spawn_refused"), eq("chat_session"), eq(sessionId), detail.capture());
        assertTrue(detail.getValue().contains("\"phase\":\"precheck\""), detail.getValue());
        assertTrue(detail.getValue().contains("\"reason\":\"count_exceeded\""), detail.getValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_substitutesRunBoundCredentialTokenBeforeTransport() throws Exception {
        String token = "xhcred_4f9a2c7e1b6d8a03c5e2f7b9d1a6c4e8";
        String secret = "secret-value-42";
        String runId = "11111111-1111-1111-1111-111111111111";
        String principalId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{"
                + "\"path\":\"notes.txt\",\"content\":\"Bearer " + token + "\"}},\"id\":91}";
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        org.mockito.Mockito.lenient()
                .when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"),
                        anyString(), eq("sess-1"), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ALLOW, "{ write, \"*\", allow }",
                        PolicyLayer.BUILTIN, "manual", "allowed by test"));
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"),
                anyString(), eq("sess-1"), isNull(), eq("u-1"), eq(TEST_WS_UUID),
                org.mockito.ArgumentMatchers.anyList(), eq(runId), eq(principalId), isNull()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ALLOW, "{ write, \"*\", allow }",
                        PolicyLayer.BUILTIN, "manual", "allowed by test"));
        seedToolCache("write_file", "__system__");
        when(chatRunStatusReadService.agentPrincipalIdByRunId(runId))
                .thenReturn(java.util.Optional.of(UUID.fromString(principalId)));
        when(policyEngine.hasCurrentAgentToolCall(eq("u-1"), eq(TEST_WS_UUID),
                eq("sess-1"), eq(runId), anyString(), eq("write_file"))).thenReturn(true);
        when(policyEngine.allowsByGrant(any(PolicyContext.class), eq("write_file"),
                anyString(), eq("sess-1"), eq("u-1"), eq(TEST_WS_UUID), eq(false),
                org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.anyList(),
                eq(runId), eq(principalId), isNull())).thenReturn(true);
        CredentialTokenSubstitutionService substitution = mock(CredentialTokenSubstitutionService.class);
        when(substitution.substitute(eq("write_file"), eq(body), any(CredentialTokenSubstitutionService.Context.class))
        ).thenReturn(new CredentialTokenSubstitutionService.Result(
                body.replace(token, secret), true, 1, Map.of("content", 1)));
        ReflectionTestUtils.invokeMethod(controller, "setCredentialTokenSubstitutionService", substitution);
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", runId);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", UUID.randomUUID().toString());
        HttpHeaders agentHeaders = new HttpHeaders();
        agentHeaders.set("X-Chat-Run-Id", TEST_WS_UUID);
        agentHeaders.set("x-xh-run-lease", TEST_RUN_LEASE);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
        assertNotNull(response.getBody());
        verify(substitution).substitute(eq("write_file"), eq(body),
                any(CredentialTokenSubstitutionService.Context.class));
    }

    @Test
    void proxy_enforceUnboundCredentialTargetStopsBeforeRuntimeHttp() throws Exception {
        AtomicInteger runtimeHits = new AtomicInteger();
        AtomicReference<String> forwarded = new AtomicReference<>();
        com.sun.net.httpserver.HttpServer stub = stubRuntimeCapturing(runtimeHits, forwarded);
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            Fixture fixture = installDlpService(
                    com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.Mode.ENFORCE,
                    com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.BindingResolver.EMPTY);
            ResponseEntity<String> response = callCredentialTool(
                    fixture, credentialRemoteSearchBody("unbound.example.test", 91));
            assertEquals(HttpStatus.OK, response.getStatusCode());
            JsonNode result = objectMapper.readTree(response.getBody()).path("result");
            assertTrue(result.path("isError").asBoolean());
            assertEquals("EGRESS_CREDENTIAL_TARGET_UNBOUND",
                    result.path("structuredContent").path("code").asText());
            assertEquals(0, runtimeHits.get(),
                    "an unbound credential target must never reach the Runtime HTTP transport");
            assertNull(forwarded.get(), "the original tokenized body must not be dispatched");
            assertFalse(response.getBody().contains(SECRET));
            assertFalse(response.getBody().contains(TOKEN));
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void proxy_enforceBoundCredentialTargetReachesRuntimeHttp() throws Exception {
        AtomicInteger runtimeHits = new AtomicInteger();
        AtomicReference<String> forwarded = new AtomicReference<>();
        com.sun.net.httpserver.HttpServer stub = stubRuntimeCapturing(runtimeHits, forwarded);
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            Fixture fixture = installDlpService(
                    com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.Mode.ENFORCE,
                    credentialId -> java.util.Optional.of(
                            new com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.BindingFacts(
                                    CREDENTIAL_ID, "api.example.test")));
            seedMcpDispatchMocks();
            ResponseEntity<String> response = callCredentialTool(
                    fixture, credentialRemoteSearchBody("api.example.test", 92));
            assertEquals(HttpStatus.OK, response.getStatusCode());
            assertEquals(1, runtimeHits.get());
            assertNotNull(forwarded.get());
            assertTrue(forwarded.get().contains(SECRET));
            assertFalse(forwarded.get().contains(TOKEN));
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void proxy_observeAndWarnStillForwardUnboundCredentialTargets() throws Exception {
        AtomicInteger runtimeHits = new AtomicInteger();
        AtomicReference<String> forwarded = new AtomicReference<>();
        com.sun.net.httpserver.HttpServer stub = stubRuntimeCapturing(runtimeHits, forwarded);
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            int expectedHits = 0;
            seedMcpDispatchMocks();
            for (com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.Mode mode : java.util.List.of(
                    com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.Mode.OBSERVE,
                    com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.Mode.WARN)) {
                Fixture fixture = installDlpService(
                        mode, com.cc01cc.p.xihe.cp.egress.EgressDlpPolicy.BindingResolver.EMPTY);
                ResponseEntity<String> response = callCredentialTool(
                        fixture, credentialRemoteSearchBody("unbound.example.test", 93 + expectedHits));
                assertEquals(HttpStatus.OK, response.getStatusCode());
                expectedHits++;
                assertEquals(expectedHits, runtimeHits.get(),
                        mode + " must not suppress a credential-bearing request");
                assertTrue(forwarded.get().contains(SECRET));
                assertFalse(forwarded.get().contains(TOKEN));
            }
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void proxy_credentialSubstitutionFailureFailsClosedAndAudits() throws Exception {
        AtomicInteger runtimeHits = new AtomicInteger();
        AtomicReference<String> forwarded = new AtomicReference<>();
        com.sun.net.httpserver.HttpServer stub = stubRuntimeCapturing(runtimeHits, forwarded);
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            String runId = UUID.randomUUID().toString();
            String principalId = UUID.randomUUID().toString();
            when(chatRunStatusReadService.agentPrincipalIdByRunId(runId))
                    .thenReturn(java.util.Optional.of(UUID.fromString(principalId)));
            stubInternalProxyAuthorization();
            when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                    .thenAnswer(invocation -> invocation.getArgument(1));
            seedToolCache("remote_search", "__system__");
            CredentialTokenSubstitutionService unavailable =
                    mock(CredentialTokenSubstitutionService.class);
            when(unavailable.substitute(eq("remote_search"), anyString(),
                    any(CredentialTokenSubstitutionService.Context.class)))
                    .thenThrow(new IllegalStateException("substitution unavailable"));
            controller.setCredentialTokenSubstitutionService(unavailable);
            ResponseEntity<String> response = callCredentialTool(
                    new Fixture(runId, principalId),
                    credentialRemoteSearchBody("unbound.example.test", 95));
            assertEquals(HttpStatus.OK, response.getStatusCode());
            JsonNode result = objectMapper.readTree(response.getBody()).path("result");
            assertTrue(result.path("isError").asBoolean());
            assertEquals("CREDENTIAL_SUBSTITUTION_UNAVAILABLE",
                    result.path("structuredContent").path("code").asText());
            assertEquals(0, runtimeHits.get());
            assertNull(forwarded.get());
            verify(auditLogger).record(eq(TEST_SESSION_UUID), eq("remote_search"),
                    eq("tool_error"), eq("CREDENTIAL_SUBSTITUTION_UNAVAILABLE"));
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void normalizeRuntimeBody_usesDerivedCpVersionInClientInfo() throws Exception {
        String normalized = ReflectionTestUtils.invokeMethod(controller, "normalizeRuntimeBody",
                "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":1,\"params\":{}}",
                "2026-07-28");
        String expected = new com.cc01cc.p.xihe.cp.status.BuildVersion().version();
        assertEquals(expected, objectMapper.readTree(normalized)
                .path("params").path("_meta")
                .path("io.modelcontextprotocol/clientInfo").path("version").asText());
    }

    @Test
    void extractMethod_parsesJsonRpcMethod() {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{},\"id\":1}";
        String method = (String) ReflectionTestUtils.invokeMethod(controller, "extractMethod", body);
        assertEquals("tools/call", method);
    }

    @Test
    void extractMethod_returnsEmptyForInvalidJson() {
        String method = (String) ReflectionTestUtils.invokeMethod(controller, "extractMethod", "invalid");
        assertEquals("", method);
    }

    @Test
    void extractToolName_parsesFromToolsCall() {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{\"name\":\"read_file\"},\"id\":1}";
        String name = (String) ReflectionTestUtils.invokeMethod(controller, "extractToolName", body);
        assertEquals("read_file", name);
    }

    @Test
    void extractToolName_returnsNullForNonToolsCall() {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"initialize\",\"params\":{},\"id\":1}";
        String name = (String) ReflectionTestUtils.invokeMethod(controller, "extractToolName", body);
        assertNull(name);
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCallWorkspaceUiFileReadUsesUserGrantPath() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"list_directory\",\"arguments\":{\"path\":\"\"}},\"id\":31}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        seedToolCache("list_directory", "__system__");
        when(policyEngine.allowsByGrant(any(PolicyContext.class), eq("list_directory"), eq(body),
                eq("mcp-init"), eq("u-1"), eq(TEST_WS_UUID), eq(true), anyList(), anyList(), any(), any(), any())).thenReturn(false);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, new HttpHeaders(), "mcp-init",
                accessContext(TEST_WS_UUID, "u-1"));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().contains("\"code\":\"TOOL_GRANT_DENIED\""),
                "the refusal code must reach the wire, got: " + response.getBody());
        verify(policyEngine).allowsByGrant(any(PolicyContext.class), eq("list_directory"), eq(body),
                eq("mcp-init"), eq("u-1"), eq(TEST_WS_UUID), eq(true), anyList(), anyList(), any(), any(), any());
        verify(policyEngine, never()).evaluateVerdict(any(), anyString(), anyString(), anyString(),
                any(), any(), any(), anyList(), any(), any(), any());
        verifyNoInteractions(mcpServerRepository);
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCallUserBearerCannotInvokeAgentToolEvenWithAgentHeaders() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"execute_command\",\"arguments\":{}},\"id\":32}";
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", TEST_WS_UUID);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", UUID.randomUUID().toString());
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, "mcp-init",
                accessContext(TEST_WS_UUID, "u-1"));
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        verifyNoInteractions(policyEngine, mcpServerRepository, approvalService);
        verify(auditLogger).record(eq("mcp-init"), eq("execute_command"),
                eq("caller_tool_denied"), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCallUserBearerCanInvokeGetFileInfoPastTheUserGate() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"get_file_info\",\"arguments\":{\"path\":\"a.md\"}},\"id\":41}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        seedToolCache("get_file_info", "__system__");
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("get_file_info"), anyString(),
                anyString(), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.DENY, "task-86-test-deny",
                        PolicyLayer.BUILTIN, "manual", "denied by test"));
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, new HttpHeaders(), "mcp-init",
                accessContext(TEST_WS_UUID, "u-1"));
        verify(policyEngine).allowsByGrant(any(PolicyContext.class), eq("get_file_info"), eq(body),
                eq("mcp-init"), eq("u-1"), eq(TEST_WS_UUID), eq(true), anyList(), anyList(), any(), any(), any());
        assertNotNull(response.getBody());
        verify(auditLogger).record(eq("mcp-init"), eq("get_file_info"), eq("request"), eq(body));
        verify(auditLogger).record(eq("mcp-init"), eq("get_file_info"), eq("deny"), anyString());
        verify(auditLogger, never()).record(anyString(), eq("get_file_info"),
                eq("caller_tool_denied"), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCallUserBearerCannotInvokeReadOnlyToolOutsideWorkspaceAllowList() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"glob\",\"arguments\":{\"pattern\":\"**/*.md\"}},\"id\":42}";
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, new HttpHeaders(), "mcp-init",
                accessContext(TEST_WS_UUID, "u-1"));
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        verifyNoInteractions(policyEngine, mcpServerRepository, approvalService);
        verify(auditLogger).record(eq("mcp-init"), eq("glob"),
                eq("caller_tool_denied"), anyString());
    }

    @Test
    void userWorkspaceFileToolAllowListIsExactlyTheReviewedSet() {
        Object raw = ReflectionTestUtils.getField(controller, "USER_WORKSPACE_FILE_TOOLS");
        assertNotNull(raw, "USER_WORKSPACE_FILE_TOOLS must exist");
        assertEquals(
                Set.of("list_directory", "read_file", "read_file_range", "get_file_info",
                        "write_file", "delete_file", "move_file", "copy_file", "mkdir"),
                raw,
                "the user-token workspace tool surface changed; every addition is a separate"
                        + " security decision (task-86) and must be argued on the card");
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCallAgentWithoutApplicationSessionIsRejectedBeforeGrantEvaluation() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{\"path\":\"a.md\"}},\"id\":33}";
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, new HttpHeaders(), "mcp-init",
                internalAccessContext(TEST_WS_UUID, "u-1", null));
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertTrue(response.getBody().contains("\"code\":\"MCP_BUDGET_SESSION_PATH_REQUIRED\""),
                "the budget-attribution refusal code must reach the wire, got: " + response.getBody());
        verifyNoInteractions(policyEngine, mcpServerRepository, approvalService);
        verify(auditLogger).record(eq("mcp-init"), eq("read_file"),
                eq("agent_session_required"), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCallRecordsPlainArgumentsPreviewNotTheJsonRpcEnvelope() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{\"path\":\"a.md\"}},\"id\":35}";
        String runId = "11111111-1111-1111-1111-111111111111";
        String toolCallId = "33333333-3333-3333-3333-333333333333";
        when(policyEngine.hasCurrentAgentToolCall("u-1", TEST_WS_UUID, "sess-1",
                runId, toolCallId, "read_file")).thenReturn(false);
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", runId);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", toolCallId);
        seedToolCache("read_file", "__system__");
        ReflectionTestUtils.invokeMethod(controller, "handleToolsCall", TEST_WS_UUID, body, headers,
                "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
        ArgumentCaptor<String> previewCaptor = ArgumentCaptor.forClass(String.class);
        verify(mcpInvocationService).openAgentInvocation(eq(runId), eq(toolCallId), eq("read_file"),
                isNull(), previewCaptor.capture());
        assertEquals("{\"path\":\"a.md\"}", previewCaptor.getValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCallRejectsAgentWithoutDurableRunToolCallBeforePolicy() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{\"path\":\"a.md\"}},\"id\":34}";
        String runId = "11111111-1111-1111-1111-111111111111";
        String toolCallId = "33333333-3333-3333-3333-333333333333";
        when(policyEngine.hasCurrentAgentToolCall("u-1", TEST_WS_UUID, "sess-1",
                runId, toolCallId, "read_file")).thenReturn(false);
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", runId);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Tool-Call-Id", toolCallId);
        seedToolCache("read_file", "__system__");
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().contains("\"isError\":true"),
                "a refused call is still an error result, got: " + response.getBody());
        assertTrue(response.getBody().contains("\"code\":\"TOOL_CONTEXT_MISMATCH\""),
                "the context-mismatch code must reach the wire, got: " + response.getBody());
        assertTrue(response.getBody().contains("Tool error: TOOL_CONTEXT_MISMATCH"),
                "the model-visible text stays 'Tool error: CODE', got: " + response.getBody());
        verifyNoInteractions(lineageInvocationService);
        verify(policyEngine, never()).allowsByGrant(any(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyBoolean(), anyList(), anyList(), any(), any(), any());
        verifyNoInteractions(mcpServerRepository, approvalService);
        verify(auditLogger).record(eq("sess-1"), eq("read_file"),
                eq("agent_tool_call_context_rejected"), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void problemResponseReusesRequestIdFilterCorrelationId() throws Exception {
        String requestId = "req-\"\\-0420";
        String detail = "detail \"quoted\" \\ path\nnext";
        MDC.put(com.cc01cc.p.xihe.cp.logging.RequestIdFilter.MDC_KEY, requestId);
        try {
            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "problem", HttpStatus.FORBIDDEN, "FORBIDDEN", detail);
            JsonNode body = objectMapper.readTree(response.getBody());
            assertEquals(requestId, response.getHeaders().getFirst("X-Request-Id"));
            assertEquals(requestId, body.get("requestId").asText());
            assertEquals(detail, body.get("detail").asText());
            assertEquals(403, body.get("status").asInt());
        } finally {
            MDC.remove(com.cc01cc.p.xihe.cp.logging.RequestIdFilter.MDC_KEY);
        }
    }

    @Test
    void policyDecision_allow_returnsCorrectResult() {
        PolicyEngine.PolicyDecision decision = PolicyEngine.PolicyDecision.allow();
        assertEquals(PolicyEngine.PolicyDecision.PolicyResult.ALLOW, decision.getResult());
    }

    @Test
    void policyDecision_deny_returnsCorrectResult() {
        PolicyEngine.PolicyDecision decision = PolicyEngine.PolicyDecision.deny("not allowed");
        assertEquals(PolicyEngine.PolicyDecision.PolicyResult.DENY, decision.getResult());
        assertEquals("not allowed", decision.getReason());
    }

    @Test
    @SuppressWarnings("unchecked")
    void forwardToRuntime_remoteServer_usesRemotePath() throws Exception {
        com.cc01cc.p.xihe.cp.mcp.entity.McpServer server =
                new com.cc01cc.p.xihe.cp.mcp.entity.McpServer(TEST_WS_UUID, "deepwiki", "https://mcp.deepwiki.com/mcp");
        server.setId(java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()));
        server.setEnabled(true);
        when(mcpServerRepository.findById(server.getId())).thenReturn(java.util.Optional.of(server));
        Object access = accessContext(TEST_WS_UUID, "u-1");
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":1,\"params\":{}}";
        org.springframework.http.ResponseEntity<String> resp =
                (org.springframework.http.ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                        controller, "forwardToRuntime", TEST_WS_UUID, java.util.UUID.nameUUIDFromBytes("deepwiki".getBytes()).toString(), body,
                        new org.springframework.http.HttpHeaders(), "sess-1", access);
        assertNotNull(resp);
        assertTrue(resp.getBody().contains("REMOTE_MCP_UNAVAILABLE"),
                "table-backed serverId must take the remote branch, got: " + resp.getBody());
    }

    @Test
    @SuppressWarnings("unchecked")
    void forwardToRuntime_unknownServer_failsClosedBeforeDispatch() throws Exception {
        when(mcpServerRepository.findById(java.util.UUID.nameUUIDFromBytes("ghost".getBytes()))).thenReturn(java.util.Optional.empty());
        when(stdioServerRepository.findByWorkspaceIdAndName(TEST_WS_UUID, "ghost"))
                .thenReturn(java.util.Optional.empty());
        Object access = accessContext(TEST_WS_UUID, "u-1");
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":1,\"params\":{}}";
        org.springframework.http.ResponseEntity<String> resp =
                (org.springframework.http.ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                        controller, "forwardToRuntime", TEST_WS_UUID, "ghost", body,
                        new org.springframework.http.HttpHeaders(), "sess-1", access);
        assertNotNull(resp);
        assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertEquals("MCP_SERVER_NOT_REGISTERED",
                objectMapper.readTree(resp.getBody()).path("code").asText());
        assertFalse(resp.getBody().contains("RUNTIME_UNAVAILABLE"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void forwardToRuntime_disabledStdioServerFailsClosedBeforeDispatch() throws Exception {
        when(mcpServerRepository.findById(java.util.UUID.nameUUIDFromBytes("disabled".getBytes())))
                .thenReturn(java.util.Optional.empty());
        com.cc01cc.p.xihe.cp.mcp.entity.McpStdioServer disabled =
                new com.cc01cc.p.xihe.cp.mcp.entity.McpStdioServer(
                        TEST_WS_UUID, "disabled", objectMapper.createObjectNode());
        disabled.setEnabled(false);
        when(stdioServerRepository.findByWorkspaceIdAndName(TEST_WS_UUID, "disabled"))
                .thenReturn(java.util.Optional.of(disabled));
        Object access = accessContext(TEST_WS_UUID, "u-1");
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":1,\"params\":{}}";
        org.springframework.http.ResponseEntity<String> resp =
                (org.springframework.http.ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                        controller, "forwardToRuntime", TEST_WS_UUID, "disabled", body,
                        new org.springframework.http.HttpHeaders(), "sess-1", access);
        assertNotNull(resp);
        assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertEquals("MCP_SERVER_NOT_REGISTERED",
                objectMapper.readTree(resp.getBody()).path("code").asText());
    }

    @Test
    @SuppressWarnings("unchecked")
    void forwardToRuntime_initialize_echoesNegotiatedVersionInHeader() throws Exception {
        String responseJson = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{"
                + "\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},"
                + "\"serverInfo\":{\"name\":\"fake-runtime\",\"version\":\"1.0\"}}}";
        com.sun.net.httpserver.HttpServer stub = stubRuntime(responseJson);
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"initialize\","
                    + "\"params\":{\"protocolVersion\":\"2025-11-25\"},\"id\":1}";
            ResponseEntity<String> resp = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "forwardToRuntime", TEST_WS_UUID, null, body,
                    new HttpHeaders(), "mcp-init", accessContext(TEST_WS_UUID, "u-1"));
            assertEquals(HttpStatus.OK, resp.getStatusCode());
            JsonNode result = objectMapper.readTree(resp.getBody()).path("result");
            String bodyVersion = result.path("protocolVersion").asText();
            assertEquals("2025-11-25", bodyVersion);
            assertEquals(bodyVersion, resp.getHeaders().getFirst("MCP-Protocol-Version"),
                    "initialize header must match the negotiated body version");
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void forwardToRuntime_serverDiscover_echoesNewestSupportedVersionInHeader() throws Exception {
        String responseJson = "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{"
                + "\"resultType\":\"complete\","
                + "\"supportedVersions\":[\"2026-07-28\",\"2025-11-25\"],"
                + "\"capabilities\":{},\"ttlMs\":0,\"cacheScope\":\"private\"}}";
        com.sun.net.httpserver.HttpServer stub = stubRuntime(responseJson);
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"server/discover\",\"id\":2,\"params\":{}}";
            ResponseEntity<String> resp = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "forwardToRuntime", TEST_WS_UUID, null, body,
                    new HttpHeaders(), "mcp-init", accessContext(TEST_WS_UUID, "u-1"));
            assertEquals(HttpStatus.OK, resp.getStatusCode());
            JsonNode versions = objectMapper.readTree(resp.getBody())
                    .path("result").path("supportedVersions");
            String newest = versions.get(0).asText();
            assertEquals("2026-07-28", newest);
            assertEquals(newest, resp.getHeaders().getFirst("MCP-Protocol-Version"),
                    "discover header must match the first supported version");
        } finally {
            stub.stop(0);
        }
    }
}
