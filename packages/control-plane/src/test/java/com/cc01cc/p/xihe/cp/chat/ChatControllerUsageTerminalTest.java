package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.mockito.ArgumentCaptor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

class ChatControllerUsageTerminalTest extends ChatControllerTestBase {
    @Test
    @SuppressWarnings("unchecked")
    void chat_enrichesLiveApprovalRequestWithPolicySummary() throws IOException {
        String requestId = UUID.randomUUID().toString();
        String sseBody = "event: approval_request\n"
                + "data: {\"requestId\":\"" + requestId + "\",\"tool\":\"write_file\","
                + "\"action\":\"Execute write_file\","
                + "\"details\":\"{\\\"tool\\\":\\\"write_file\\\",\\\"arguments\\\":{\\\"path\\\":\\\"secret.md\\\"}}\","
                + "\"expiresAt\":\"2099-01-01T00:00:00Z\",\"agentOnly\":\"discard\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, sseBody.getBytes(StandardCharsets.UTF_8).length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Please write the file",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("approval_request"), payload.capture(), eq(primaryParticipantId()));
        Map<String, Object> event = (Map<String, Object>) payload.getValue();
        Map<String, Object> policy = (Map<String, Object>) event.get("policy");
        assertEquals(requestId, event.get("requestId"));
        assertEquals("ask", policy.get("effect"));
        assertEquals("builtin", policy.get("sourceLayer"));
        assertEquals("write", policy.get("actionClass"));
        assertEquals("structured", policy.get("shape"));
        assertTrue(policy.get("reason") instanceof String reason && !reason.isBlank());
        assertFalse(policy.toString().contains("secret.md"));
        String historyPreview = jdbcTemplate.queryForObject(
                "SELECT payload::text FROM approval_history "
                        + "WHERE request_id = CAST(? AS UUID) AND event_type = 'requested'",
                String.class, requestId);
        assertNotNull(historyPreview, "PLAN-0464 T1.5: the approval creation writes approval_history");
        assertFalse(historyPreview.contains("\"policy\""));
        assertEquals("pending", event.get("state"));
        assertEquals(Boolean.FALSE, event.get("replayed"));
        assertFalse(event.containsKey("agentOnly"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void chat_answererRejectDoesNotParkTheRunOrPushACard() throws IOException {
        String requestId = UUID.randomUUID().toString();
        String sseBody = "event: approval_request\n"
                + "data: {\"requestId\":\"" + requestId + "\",\"tool\":\"write_file\","
                + "\"action\":\"Execute write_file\",\"details\":\"preview\","
                + "\"expiresAt\":\"2099-01-01T00:00:00Z\"}\n\n"
                + "event: probe\ndata: {\"marker\":true}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, sseBody.getBytes(StandardCharsets.UTF_8).length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        doReturn(Map.of("status", "accepted")).when(approvalAgentClient)
                .respond(anyString(), anyBoolean(), anyString(), any());
        doReturn(new AnswererChain.Resolution(AutoReviewAnswerer.ID,
                ApprovalAnswerer.Outcome.DENY, "denied by review"))
                .when(answererChain).resolve(any());
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Please write the file",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        verify(approvalAgentClient, timeout(5000)).respond(
                eq(requestId), eq(false), eq("reject"), eq("denied by review"));
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("probe"), any(), eq(primaryParticipantId()));
        verify(sseEmitterManager, never()).send(eq(sessionId), eq("approval_request"), any(), any());
        ChatRun run = chatRunRepository.findById(UUID.fromString((String) response.getBody().get("runId")))
                .orElseThrow();
        assertNotEquals("awaiting_approval", run.getStatus(),
                "an answerer-rejected ask must not park the run");
    }

    @Test
    void chat_withUsageEvent_persistsExtensionAndWritesTokenCount() throws IOException {
        String sseBody = "event: token\ndata: {\"content\":\"hi\"}\n\n"
                + "event: usage\ndata: {\"usage\":{\"inputTokens\":120,\"outputTokens\":30,\"totalTokens\":150,"
                + "\"estimatedInputTokens\":140,\"source\":\"real\"}}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "usage persistence probe",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("succeeded", run.getStatus());
            assertEquals(150, run.getTokenCount());
            String payload = usageEventPayload(runId);
            assertTrue(payload.contains("source"), "usage event payload must carry source tag");
            assertTrue(payload.contains("totalTokens"), "usage event payload must carry the token counts");
        });
    }

    @Test
    void chat_withUsageEvent_mapsCostFromPricingAndRelaysToUi() throws IOException {
        com.cc01cc.p.xihe.cp.config.entity.ConfigEntity pricing = new com.cc01cc.p.xihe.cp.config.entity.ConfigEntity();
        pricing.setLayer("instance");
        pricing.setDomain("pricing");
        pricing.setConfigKey("models");
        pricing.setConfigValue("{\"deepseek/deepseek-v4-flash\":{\"inputPerMTok\":0.27,\"outputPerMTok\":1.10,\"currency\":\"USD\"}}");
        configJpaRepository.save(pricing);
        String sseBody = "event: token\ndata: {\"content\":\"hi\"}\n\n"
                + "event: usage\ndata: {\"usage\":{\"inputTokens\":120,\"outputTokens\":30,\"totalTokens\":150,"
                + "\"estimatedInputTokens\":0,\"source\":\"real\",\"model\":\"deepseek/deepseek-v4-flash\"}}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "usage cost mapping probe",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            String payload = usageEventPayload(runId);
            assertTrue(payload.contains("\"costSource\":\"price_table\""),
                    "mapped payload must carry costSource=price_table");
            assertEquals(0, new java.math.BigDecimal("0.0000654").compareTo(usageCost(payload)),
                    "mapped payload must carry the computed cost: " + payload);
            assertTrue(payload.contains("deepseek/deepseek-v4-flash"),
                    "mapped payload must carry the model key");
        });
    }

    @Test
    void chat_withUnmappedModel_writesNullCostAndUnmappedSource() throws IOException {
        String sseBody = "event: token\ndata: {\"content\":\"hi\"}\n\n"
                + "event: usage\ndata: {\"usage\":{\"inputTokens\":10,\"outputTokens\":5,\"totalTokens\":15,"
                + "\"estimatedInputTokens\":0,\"source\":\"estimated\",\"model\":\"openai/gpt-4o\"}}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "usage unmapped probe",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            String payload = usageEventPayload(runId);
            assertTrue(payload.contains("\"costSource\":\"unmapped\""),
                    "unmapped model must carry costSource=unmapped");
            assertTrue(payload.contains("\"cost\":null"),
                    "unmapped model must carry cost=null (never 0)");
            assertTrue(payload.contains("model not in pricing config"),
                    "unmapped row must carry a costNote reason");
        });
    }

    @Test
    void chat_terminalSuccessRequestsCheckpointSeal() throws IOException {
        String sseBody = "event: token\ndata: {\"content\":\"ok\"}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, sseBody.getBytes(StandardCharsets.UTF_8).length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(sseBody.getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "seal on success",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("succeeded", run.getStatus());
        });
        verify(runCheckpointService, timeout(5000)).requestCapture(runId);
    }

    @Test
    void chat_streamingMarkedApprovalThenToolCompletionReachesSuccessTerminalAndSeals() {
        CountDownLatch releaseStream = new CountDownLatch(1);
        doReturn(Map.of("status", "accepted")).when(approvalAgentClient)
                .respond(anyString(), anyBoolean(), anyString(), any());
        String toolCallId = UUID.randomUUID().toString();
        String pendingApprovalId = UUID.randomUUID().toString();
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("event: token\ndata: {\"content\":\"first\"}\n\n"
                        + "event: approval_request\n"
                        + "data: {\"requestId\":\"" + pendingApprovalId + "\",\"tool\":\"write_file\","
                        + "\"action\":\"Execute write_file\",\"details\":\"preview\","
                        + "\"expiresAt\":\"2099-01-01T00:00:00Z\"}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
                try {
                    releaseStream.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                out.write(("event: tool_call\n"
                        + "data: {\"type\":\"tool_call\",\"tool\":\"write_file\","
                        + "\"arguments\":{\"path\":\"a.txt\"},\"run_id\":\"" + toolCallId + "\"}\n\n"
                        + "event: tool_result\n"
                        + "data: {\"type\":\"tool_result\",\"tool\":\"write_file\",\"result\":\"ok\","
                        + "\"run_id\":\"" + toolCallId + "\"}\n\n"
                        + "event: token\ndata: {\"content\":\"done\"}\n\n"
                        + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "stream then approve",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        assertNull(response.getBody().get("operationId"), "PLAN-0464 T1.1: no operationId on the wire");
        try {
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
                assertEquals("awaiting_approval",
                        chatRunRepository.findById(UUID.fromString(runId)).orElseThrow().getStatus());
            });
            verify(sseEmitterManager, timeout(5000).atLeastOnce()).send(eq(sessionId), eq("token"), any(), eq(primaryParticipantId()));
            verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("approval_request"), any(), eq(primaryParticipantId()));
            String approvalRequestId = approvalService.findActiveForRun(runId, userId, workspaceId).stream()
                    .map(row -> (String) row.get("requestId"))
                    .findFirst()
                    .orElseThrow();
            ResponseEntity<Map> decision = restClient.exchange(
                    baseUrl + "/api/v1/chat/approvals/" + approvalRequestId + "/decision",
                    HttpMethod.POST, new HttpEntity<>(Map.of("decision", "once"), headers), Map.class);
            assertEquals(HttpStatus.OK, decision.getStatusCode());
            assertEquals("running",
                    chatRunRepository.findById(UUID.fromString(runId)).orElseThrow().getStatus());
        } finally {
            releaseStream.countDown();
        }
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            assertEquals("succeeded",
                    chatRunRepository.findById(UUID.fromString(runId)).orElseThrow().getStatus());
        });
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID)",
                Integer.class, runId), "PLAN-0464 T1.3: exactly one terminal history row");
        verify(runCheckpointService, timeout(5000)).requestCapture(runId);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            assertEquals("completed", jdbcTemplate.queryForObject(
                    "SELECT status FROM mcp_invocations WHERE run_id = CAST(? AS UUID) "
                            + "AND tool_call_id = CAST(? AS UUID) AND source = 'agent'",
                    String.class, runId, toolCallId));
        });
    }

    @Test
    void chat_terminalSuccessWhileAwaitingApprovalStillTransitionsAndSeals() {
        String pendingApprovalId = UUID.randomUUID().toString();
        String sseBody = "event: token\ndata: {\"content\":\"first\"}\n\n"
                + "event: approval_request\n"
                + "data: {\"requestId\":\"" + pendingApprovalId + "\",\"tool\":\"write_file\","
                + "\"action\":\"Execute write_file\",\"details\":\"preview\","
                + "\"expiresAt\":\"2099-01-01T00:00:00Z\"}\n\n"
                + "event: token\ndata: {\"content\":\"second\"}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
            exchange.sendResponseHeaders(200, sseBody.getBytes(StandardCharsets.UTF_8).length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(sseBody.getBytes(StandardCharsets.UTF_8));
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "terminal while awaiting approval",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");
        assertNull(response.getBody().get("operationId"), "PLAN-0464 T1.1: no operationId on the wire");
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("approval_request"), any(), eq(primaryParticipantId()));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            assertEquals("succeeded",
                    chatRunRepository.findById(UUID.fromString(runId)).orElseThrow().getStatus());
        });
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID)",
                Integer.class, runId), "PLAN-0464 T1.3: exactly one terminal history row");
        verify(runCheckpointService, timeout(5000)).requestCapture(runId);
    }

    @Test
    void chat_agentErrorTerminalPathRequestsCheckpointSeal() throws IOException {
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            byte[] body = "{\"code\":\"LLM_PROVIDER_UNREACHABLE\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(502, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "seal on agent error",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");
        verify(runCheckpointService, timeout(5000)).requestCapture(runId);
    }

    @Test
    void chatAgentFailClosedCodeSurvivesToRunTerminalAndSseError() {
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            byte[] body = "{\"code\":\"RAG_QUERY_FAILED\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(502, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "agent fail-closed code",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("RAG_QUERY_FAILED", run.getErrorCode());
        });
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("error"), any(), eq(primaryParticipantId()));
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("done"), any(), eq(primaryParticipantId()));
    }

    @Test
    void chatToolRouteUnsupportedCodeSurvivesToRunTerminal() {
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            byte[] body = "{\"code\":\"LLM_TOOL_ROUTE_UNSUPPORTED\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(400, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "tool route unsupported",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("LLM_TOOL_ROUTE_UNSUPPORTED", run.getErrorCode());
        });
    }

    @Test
    void chatToolArgumentsTruncatedCodeSurvivesToRunTerminal() {
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            byte[] body = "{\"code\":\"LLM_TOOL_ARGUMENTS_TRUNCATED\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(400, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "tool arguments truncated",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("LLM_TOOL_ARGUMENTS_TRUNCATED", run.getErrorCode());
        });
    }

    @Test
    void chatOutputTruncatedCodeSurvivesToRunTerminalWithoutCompactionRetry() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            calls.incrementAndGet();
            byte[] body = "{\"code\":\"LLM_OUTPUT_TRUNCATED\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(400, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "output truncated",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("LLM_OUTPUT_TRUNCATED", run.getErrorCode());
        });
        assertEquals(1, calls.get());
    }

    @Test
    void cancelRunTerminalPathRequestsCheckpointSeal() {
        ChatRun run = new ChatRun(UUID.randomUUID().toString(), sessionId, userId, workspaceId,
                "cancel-idem-" + UUID.randomUUID(), "hash", "openai", "gpt-test", "none", "running");
        chatRunRepository.save(run);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + run.getId() + "/cancel", HttpMethod.POST,
                new HttpEntity<>(Map.of("reason", "user_requested"), headers), Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("cancel_accepted", response.getBody().get("status"));
        assertEquals("cancelled", chatRunRepository.findById(run.getId()).orElseThrow().getStatus());
        verify(runCheckpointService, timeout(5000)).requestCapture(run.getId().toString());
    }
}
