package com.cc01cc.p.xihe.cp.mcp;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import com.cc01cc.p.xihe.cp.chat.ApprovalService;
import com.cc01cc.p.xihe.cp.policy.PolicyEffect;
import com.cc01cc.p.xihe.cp.policy.PolicyContext;
import com.cc01cc.p.xihe.cp.policy.PolicyLayer;
import com.cc01cc.p.xihe.cp.policy.PolicyVerdict;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.ToolShape;
import com.cc01cc.p.xihe.cp.policy.SafePolicySummary;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.mockito.ArgumentCaptor;
import java.time.Instant;
import java.util.UUID;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class McpProxyApprovalGateTest extends McpProxyTestBase {
    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_requireApproval_failsClosedBeforeRuntimeForward() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{}},\"id\":7}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        when(approvalService.recordGatePending(eq("sess-1"), any(), eq("u-1"),
                eq(TEST_WS_UUID), eq("write_file"), eq(body), any(Instant.class)))
                .thenReturn(java.util.Optional.of(ApprovalService.GateApprovalOutcome.parked(stubApproval(
                        "79797979-7979-7979-7979-797979797979"))));
        Map<String, Map<String, String>> cache =
                (Map<String, Map<String, String>>) ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        Map<String, Instant> timestamps =
                (Map<String, Instant>) ReflectionTestUtils.getField(toolTimeoutService, "cacheTimestamps");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of("write_file", "__system__")));
        timestamps.put(TEST_WS_UUID, Instant.now());
        Object access = internalAccessContext(TEST_WS_UUID, "u-1", "sess-1");
        HttpHeaders agentHeaders = new HttpHeaders();
        agentHeaders.set("X-Chat-Run-Id", TEST_WS_UUID);
        agentHeaders.set("x-xh-run-lease", TEST_RUN_LEASE);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                agentHeaders, "sess-1", access);
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertTrue(response.getBody().contains("\"code\":\"APPROVAL_REQUIRED\""));
        verify(sseEmitterManager).send(eq("sess-1"), eq("tool_exec_approval_required"), any());
        verifyNoInteractions(mcpInvocationService);
        verifyNoInteractions(mcpServerRepository);
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_applyPatch_requiresApprovalBeforeRuntimeForward() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"apply_patch\",\"arguments\":{"
                + "\"patches\":[{\"path\":\"new.md\",\"expectedHash\":\"\","
                + "\"hunks\":[{\"before\":\"\",\"after\":\"new\"}]}]}},\"id\":12}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("apply_patch"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        when(approvalService.recordGatePending(eq("sess-1"), any(), eq("u-1"),
                eq(TEST_WS_UUID), eq("apply_patch"), eq(body), any(Instant.class)))
                .thenReturn(java.util.Optional.of(ApprovalService.GateApprovalOutcome.parked(stubApproval(
                        "79797979-7979-7979-7979-797979797980"))));
        when(policyEngine.faceOf(any(PolicyContext.class), eq("apply_patch")))
                .thenReturn(new ToolFaceRegistry.Face(ToolFaceRegistry.ACTION_WRITE, ToolShape.STRUCTURED));
        seedToolCache("apply_patch", "__system__");
        HttpHeaders agentHeaders = new HttpHeaders();
        agentHeaders.set("X-Chat-Run-Id", TEST_WS_UUID);
        agentHeaders.set("x-xh-run-lease", TEST_RUN_LEASE);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                agentHeaders, "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertTrue(response.getBody().contains("\"code\":\"APPROVAL_REQUIRED\""));
        verify(sseEmitterManager).send(eq("sess-1"), eq("tool_exec_approval_required"), any());
        verifyNoInteractions(mcpServerRepository);
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_sessionFingerprintHitSkipsTheApprovalGate() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{}},\"id\":8}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        seedToolCache("write_file", "__system__");
        when(approvalService.tryReuseSessionGrant(eq("sess-1"), eq(TEST_WS_UUID),
                eq("write_file"), anyString())).thenReturn(true);
        HttpHeaders agentHeaders = new HttpHeaders();
        agentHeaders.set("X-Chat-Run-Id", TEST_WS_UUID);
        agentHeaders.set("x-xh-run-lease", TEST_RUN_LEASE);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                agentHeaders, "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
        assertNotEquals(HttpStatus.CONFLICT, response.getStatusCode());
        verify(approvalService).tryReuseSessionGrant(eq("sess-1"), eq(TEST_WS_UUID),
                eq("write_file"), anyString());
        verify(approvalService, never()).recordGatePending(any(), any(), any(), any(), any(), any(), any());
        verify(sseEmitterManager, never()).send(eq("sess-1"), eq("tool_exec_approval_required"), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_gateCreatesPendingRowAndReturnsJsonRpcApprovalFrame() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{\"path\":\"a.md\"}},\"id\":7}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        seedToolCache("write_file", "__system__");
        ChatApproval row = new ChatApproval(
                "77000000-0000-0000-0000-000000000001",
                TEST_WS_UUID,
                "sess-1",
                "u-1",
                TEST_WS_UUID,
                "write_file",
                "Execute write_file",
                "preview",
                "pending",
                Instant.now().plusSeconds(300));
        when(approvalService.recordGatePending(eq("sess-1"), eq(TEST_WS_UUID), eq("u-1"),
                eq(TEST_WS_UUID), eq("write_file"), eq(body), any(Instant.class)))
                .thenReturn(java.util.Optional.of(ApprovalService.GateApprovalOutcome.parked(row)));
        when(approvalService.livePayload(row))
                .thenReturn(Map.of("requestId", row.getRequestId().toString(), "state", "pending"));
        HttpHeaders agentHeaders = new HttpHeaders();
        agentHeaders.set("X-Chat-Run-Id", TEST_WS_UUID);
        agentHeaders.set("x-xh-run-lease", TEST_RUN_LEASE);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                agentHeaders, "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals(org.springframework.http.MediaType.APPLICATION_JSON,
                response.getHeaders().getContentType());
        JsonNode frame = objectMapper.readTree(response.getBody());
        assertEquals("2.0", frame.get("jsonrpc").asText());
        assertEquals(7, frame.get("id").asInt());
        assertEquals("APPROVAL_REQUIRED", frame.get("error").get("message").asText());
        JsonNode data = frame.get("error").get("data");
        assertEquals("APPROVAL_REQUIRED", data.get("code").asText());
        assertEquals(row.getRequestId().toString(), data.get("approvalRequestId").asText());
        assertEquals("write_file", data.get("tool").asText());
        assertEquals(row.getExpiresAt().toString(), data.get("expiresAt").asText());
        assertEquals("X-Xihe-Approval-Request-Id", data.get("retryHeader").asText());
        assertEquals("/api/v1/chat/runs/" + TEST_WS_UUID, data.get("statusUrl").asText());
        verify(sseEmitterManager).send(eq("sess-1"), eq("approval_request"), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_gateAnswererRejectReturnsTerminalJsonRpcDenialWithoutCard() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{\"path\":\"a.md\"}},\"id\":7}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        seedToolCache("write_file", "__system__");
        ChatApproval rejected = new ChatApproval(
                "77000000-0000-0000-0000-000000000002",
                TEST_WS_UUID,
                "sess-1",
                "u-1",
                TEST_WS_UUID,
                "write_file",
                "Execute write_file",
                "preview",
                "rejected",
                Instant.now().plusSeconds(300));
        rejected.setApproved(false);
        rejected.setDecisionKind("reject");
        when(approvalService.recordGatePending(eq("sess-1"), eq(TEST_WS_UUID), eq("u-1"),
                eq(TEST_WS_UUID), eq("write_file"), eq(body), any(Instant.class)))
                .thenReturn(java.util.Optional.of(ApprovalService.GateApprovalOutcome.rejected(rejected)));
        HttpHeaders agentHeaders = new HttpHeaders();
        agentHeaders.set("X-Chat-Run-Id", TEST_WS_UUID);
        agentHeaders.set("x-xh-run-lease", TEST_RUN_LEASE);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                agentHeaders, "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals(org.springframework.http.MediaType.APPLICATION_JSON,
                response.getHeaders().getContentType());
        JsonNode frame = objectMapper.readTree(response.getBody());
        assertEquals("2.0", frame.get("jsonrpc").asText());
        assertEquals(7, frame.get("id").asInt());
        assertNotEquals(-32003, frame.get("error").get("code").asInt(), "never the approval signal code");
        assertEquals("APPROVAL_REJECTED", frame.get("error").get("message").asText());
        JsonNode data = frame.get("error").get("data");
        assertEquals("APPROVAL_REJECTED", data.get("code").asText());
        assertEquals(rejected.getRequestId().toString(), data.get("approvalRequestId").asText());
        assertFalse(data.has("retryHeader"));
        assertFalse(data.has("statusUrl"));
        verify(sseEmitterManager, never()).send(eq("sess-1"), eq("approval_request"), any());
        verify(approvalService, never()).livePayload(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_userDirectWorkspaceMutation_bypassesApprovalGate() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{}},\"id\":9}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        when(approvalService.recordGatePending(eq("sess-1"), any(), eq("u-1"),
                eq(TEST_WS_UUID), eq("write_file"), eq(body), any(Instant.class)))
                .thenReturn(java.util.Optional.of(ApprovalService.GateApprovalOutcome.parked(stubApproval(
                        "79797979-7979-7979-7979-797979797981"))));
        Map<String, Map<String, String>> cache =
                (Map<String, Map<String, String>>) ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        Map<String, Instant> timestamps =
                (Map<String, Instant>) ReflectionTestUtils.getField(toolTimeoutService, "cacheTimestamps");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of("write_file", "__system__")));
        timestamps.put(TEST_WS_UUID, Instant.now());
        Object access = accessContext(TEST_WS_UUID, "u-1");
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                new HttpHeaders(), "sess-1", access);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode(),
                "the user-direct call must dispatch, not open the approval gate");
        assertEquals("RUNTIME_UNAVAILABLE",
                objectMapper.readTree(response.getBody()).path("code").asText());
        verify(approvalService, never()).recordGatePending(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_grantDenied_doesNotEvaluateApproval() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{}},\"id\":10}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.allowsByGrant(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), eq("u-1"), eq(TEST_WS_UUID), anyBoolean(), anyList(), anyList(), any(), any(), any())).thenReturn(false);
        seedToolCache("write_file", "__system__");
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                new HttpHeaders(), "sess-1", accessContext(TEST_WS_UUID, "u-1"));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().contains("\"code\":\"TOOL_GRANT_DENIED\""),
                "the refusal code must reach the wire, got: " + response.getBody());
        assertTrue(response.getBody().contains("Tool error: TOOL_GRANT_DENIED"),
                "the model-visible text stays 'Tool error: CODE', got: " + response.getBody());
        verify(policyEngine, never()).evaluateVerdict(any(PolicyContext.class), anyString(), anyString(),
                anyString(), any(), any(), any(), anyList(), any(), any(), any());
        verify(approvalService, never()).recordGatePending(any(), any(), any(), any(), any(), any(), any());
        verify(sseEmitterManager, never()).send(eq("sess-1"), eq("tool_exec_approval_required"), any());
        verify(sseEmitterManager).send(eq("sess-1"), eq("tool_exec_denied"),
                eq(Map.of("tool", "write_file", "reason", "authorization grant denied")));
        verify(auditLogger).record(eq("sess-1"), eq("write_file"),
                eq("authorization_grant_denied"), eq("no matching grant or workspace membership"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_internalAgentWithDurableContextDoesNotUseUserOnlyGrant() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{}},\"id\":11}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "ask", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        seedToolCache("write_file", "__system__");
        HttpHeaders headers = durableToolCallHeaders();
        String runId = headers.getFirst("X-Chat-Run-Id");
        when(approvalService.recordGatePending(eq("sess-1"), eq(runId), eq("u-1"),
                eq(TEST_WS_UUID), eq("write_file"), eq(body), any(Instant.class)))
                .thenReturn(java.util.Optional.of(ApprovalService.GateApprovalOutcome.parked(stubApproval(
                        "79797979-7979-7979-7979-797979797982"))));
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body,
                headers, "sess-1", internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        org.mockito.ArgumentCaptor<Boolean> userOnly = org.mockito.ArgumentCaptor.forClass(Boolean.class);
        verify(policyEngine).allowsByGrant(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), eq("u-1"), eq(TEST_WS_UUID), userOnly.capture(), anyList(), anyList(), any(), any(), any());
        assertFalse(userOnly.getValue(), "internal service identity, not missing headers, selects Agent path");
        verify(approvalService).recordGatePending(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void skillReadIsRefusedWhenTheRunCarriesNoAgentPrincipal() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(chatRunStatusReadService.agentPrincipalIdByRunId(anyString()))
                .thenReturn(java.util.Optional.<java.util.UUID>empty());
        seedToolCache("skill_read", "__cp__");
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{\"name\":\"skill_read\","
                + "\"arguments\":{\"skill\":\"" + java.util.UUID.randomUUID() + "\"}},\"id\":21}";
        ResponseEntity<String> response = invokeToolsCallAsAgent(body);
        assertRefusedForUnstampedRun(response);
    }

    @Test
    void acquireCredentialIsRefusedWhenTheRunCarriesNoAgentPrincipal() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(chatRunStatusReadService.agentPrincipalIdByRunId(anyString()))
                .thenReturn(java.util.Optional.<java.util.UUID>empty());
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{"
                + "\"name\":\"acquire_credential\",\"arguments\":{\"credentialId\":\""
                + java.util.UUID.randomUUID() + "\",\"reason\":\"deny path probe\"}},\"id\":22}";
        ResponseEntity<String> response = invokeToolsCallAsAgent(body);
        assertRefusedForUnstampedRun(response);
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_allowPathAttachesSafePolicySummaryToMcpInvocation() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"read_file\",\"arguments\":{\"path\":\"secret-body-marker\"}},\"id\":11}";
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("read_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ALLOW, "{ read, \"*\", allow }",
                        PolicyLayer.BUILTIN, "manual", "allowed by read rules"));
        seedToolCache("read_file", "__system__");
        UUID invocationId = UUID.randomUUID();
        when(mcpInvocationService.findAgentInvocation(anyString(), anyString()))
                .thenReturn(java.util.Optional.of(invocationId));
        when(mcpInvocationService.startDispatchAttempt(eq(invocationId), isNull()))
                .thenReturn(java.util.Optional.of(UUID.randomUUID()));
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":11}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", TEST_WS_UUID);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);
            headers.set("X-Tool-Call-Id", UUID.randomUUID().toString());
            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
            assertEquals(HttpStatus.OK, response.getStatusCode());
            ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
            verify(mcpInvocationService).attachPolicySummary(eq(invocationId), summary.capture());
            JsonNode root = objectMapper.readTree(summary.getValue());
            Set<String> keys = new HashSet<>();
            root.propertyNames().forEach(keys::add);
            assertEquals(SafePolicySummary.POLICY_KEYS, keys);
            assertEquals(Set.of("effect", "sourceLayer", "matchedRule", "reason", "mode",
                    "allowedBy", "actionClass", "shape", "reused"), keys);
            assertEquals("allow", root.get("effect").asText());
            assertEquals("builtin", root.get("sourceLayer").asText());
            assertEquals("{ read, \"*\", allow }", root.get("matchedRule").asText());
            assertEquals("manual", root.get("mode").asText());
            assertEquals("read", root.get("actionClass").asText());
            assertEquals("structured", root.get("shape").asText());
            assertTrue(root.get("allowedBy").isNull());
            assertTrue(root.get("reused").isNull(), "reuse is not applicable to a rule allow");
            assertFalse(summary.getValue().contains("secret-body-marker"),
                    "raw request content must never reach the verdict snapshot");
            assertFalse(summary.getValue().contains("arguments"));
            assertFalse(summary.getValue().contains("details"));
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_autoAllowRecordsAllowedByMarker() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{\"path\":\"secret-body-marker\"}},\"id\":13}";
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }",
                        PolicyLayer.SESSION, "auto", "requires approval for domain write")
                        .allowedByMode("auto@SESSION"));
        when(policyEngine.faceOf(any(PolicyContext.class), eq("write_file")))
                .thenReturn(new ToolFaceRegistry.Face("write", ToolShape.STRUCTURED));
        seedToolCache("write_file", "__system__");
        UUID invocationId = UUID.randomUUID();
        when(mcpInvocationService.findAgentInvocation(anyString(), anyString()))
                .thenReturn(java.util.Optional.of(invocationId));
        when(mcpInvocationService.startDispatchAttempt(eq(invocationId), isNull()))
                .thenReturn(java.util.Optional.of(UUID.randomUUID()));
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":13}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", TEST_WS_UUID);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);
            headers.set("X-Tool-Call-Id", UUID.randomUUID().toString());
            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
            assertEquals(HttpStatus.OK, response.getStatusCode());
            ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
            verify(mcpInvocationService).attachPolicySummary(eq(invocationId), summary.capture());
            JsonNode root = objectMapper.readTree(summary.getValue());
            assertEquals("allow", root.get("effect").asText());
            assertEquals("session", root.get("sourceLayer").asText());
            assertEquals("auto", root.get("mode").asText());
            assertEquals("auto@session", root.get("allowedBy").asText());
            assertEquals("write", root.get("actionClass").asText());
            assertFalse(summary.getValue().contains("secret-body-marker"));
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_denyPath_createsNoItemAndNoVerdictSnapshot() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{\"path\":\"secret-body-marker\"}},\"id\":12}";
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.DENY, "{ write, \"**\", deny }",
                        PolicyLayer.INSTANCE, "manual", "denied by { write, \"**\", deny } (write)"));
        seedToolCache("write_file", "__system__");
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", TEST_WS_UUID);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().contains("Tool error: TOOL_GRANT_DENIED"),
                "a policy deny must be coded, got: " + response.getBody());
        verifyNoInteractions(mcpInvocationService);
        verify(sseEmitterManager).send(eq("sess-1"), eq("tool_exec_denied"), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_approvalGrantFailure_neverDispatchesOrAttaches() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{\"path\":\"secret-body-marker\"}},\"id\":15}";
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }",
                        PolicyLayer.BUILTIN, "manual", "mutation requires approval"));
        when(approvalService.consumeApprovedGrant(anyString(), any(), any(), any(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("approval store unavailable"));
        seedToolCache("write_file", "__system__");
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", TEST_WS_UUID);
        headers.set("x-xh-run-lease", TEST_RUN_LEASE);
        headers.set("X-Xihe-Approval-Request-Id", "grant-1");
        assertThrows(RuntimeException.class, () -> ReflectionTestUtils.invokeMethod(
                controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                internalAccessContext(TEST_WS_UUID, "u-1", "sess-1")));
        verifyNoInteractions(mcpInvocationService);
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_missingInvocationStillDispatchesWithoutAttempt() throws Exception {
        when(requestRewriter.rewrite(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        seedToolCache("read_file", "__system__");
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":14}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", TEST_WS_UUID);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);
            String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"read_file\",\"arguments\":{}},\"id\":14}";
            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1",
                    internalAccessContext(TEST_WS_UUID, "u-1", "sess-1"));
            assertEquals(HttpStatus.OK, response.getStatusCode());
            verify(mcpInvocationService, org.mockito.Mockito.times(2))
                    .findAgentInvocation(anyString(), anyString());
            verify(mcpInvocationService, never()).startDispatchAttempt(any(), anyString());
        } finally {
            stub.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void handleToolsCall_matchingApprovalGrant_forwardsToRuntimeOnce() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"write_file\",\"arguments\":{}},\"id\":8}";
        when(requestRewriter.rewrite(anyString(), eq(body), anyString())).thenReturn(body);
        when(policyEngine.evaluateVerdict(any(PolicyContext.class), eq("write_file"), eq(body),
                eq("sess-1"), any(), any(), any(), anyList(), any(), any(), any()))
                .thenReturn(PolicyVerdict.of(PolicyEffect.ASK, "{ write, \"*\", ask }", PolicyLayer.BUILTIN,
                        "manual", "mutation requires approval"));
        when(approvalService.consumeApprovedGrant(
                eq("grant-1"), eq("u-1"), eq(TEST_WS_UUID), eq("sess-1"), eq("write_file"), eq(body)))
                .thenReturn(true);
        Map<String, Map<String, String>> cache =
                (Map<String, Map<String, String>>) ReflectionTestUtils.getField(toolTimeoutService, "toolServerCache");
        Map<String, Instant> timestamps =
                (Map<String, Instant>) ReflectionTestUtils.getField(toolTimeoutService, "cacheTimestamps");
        cache.put(TEST_WS_UUID, new ConcurrentHashMap<>(Map.of("write_file", "__system__")));
        timestamps.put(TEST_WS_UUID, Instant.now());
        com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/internal/v1/runtime/workspaces/" + TEST_WS_UUID + "/mcp", exchange -> {
            byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"content\":[]},\"id\":8}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        stub.start();
        try {
            ReflectionTestUtils.setField(controller, "runtimeBaseUrl",
                    "http://127.0.0.1:" + stub.getAddress().getPort());
            Object access = internalAccessContext(TEST_WS_UUID, "u-1", "sess-1");
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Chat-Run-Id", TEST_WS_UUID);
            headers.set("x-xh-run-lease", TEST_RUN_LEASE);
            headers.set("X-Xihe-Approval-Request-Id", "grant-1");
            ResponseEntity<String> response = (ResponseEntity<String>) ReflectionTestUtils.invokeMethod(
                    controller, "handleToolsCall", TEST_WS_UUID, body, headers, "sess-1", access);
            assertEquals(HttpStatus.OK, response.getStatusCode());
            verify(approvalService).consumeApprovedGrant(
                    "grant-1", "u-1", TEST_WS_UUID, "sess-1", "write_file", body);
        } finally {
            stub.stop(0);
        }
    }
}
