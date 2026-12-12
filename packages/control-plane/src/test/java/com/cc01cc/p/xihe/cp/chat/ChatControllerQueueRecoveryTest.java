package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentTestData;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.LoggerFactory;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.awaitility.Awaitility.await;

class ChatControllerQueueRecoveryTest extends ChatControllerTestBase {
    @Test
    void aQueuedRunAlreadyTerminalizedByReconciliationIsNotTerminalizedByTheDrain() {
        requestQueue.clear();
        AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
        AGENT_AVAILABLE.set(true);
        healthMonitor.pollHealth();
        AGENT_AVAILABLE.set(false);
        healthMonitor.pollHealth();
        stubAgentSuccessReply();
        String idempotencyKey = "collision-" + UUID.randomUUID();
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Parked, then expired, then drained",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId,
                "branchId", branchId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        ch.qos.logback.classic.Logger controllerLogger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(ChatController.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        controllerLogger.addAppender(appender);
        try {
            ResponseEntity<Map> response = restClient.exchange(
                    baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
            assertEquals("queued", response.getBody().get("status"));
            String runId = String.valueOf(response.getBody().get("runId"));
            assertEquals(1, requestQueue.size());
            chatRunTerminalService.terminalize(new ChatRunTerminalService.TerminalRequest(
                    runId, java.util.List.of("queued"), "ambiguous", "ambiguous", "QUEUE_EXPIRED",
                    "The queued chat request expired before the agent recovered", 0, 0,
                    ChatRunTerminalService.TerminalSource.RECONCILIATION, null, null));
            assertEquals("ambiguous", jdbcTemplate.queryForObject(
                    "SELECT status FROM chat_runs WHERE CAST(id AS VARCHAR) = ?", String.class, runId));
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
            await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() -> assertEquals(0, requestQueue.size(),
                    "the drain must consume the stale entry"));
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID)",
                    Integer.class, runId), "the run must keep exactly one terminal history row");
            assertEquals("ambiguous", jdbcTemplate.queryForObject(
                    "SELECT status FROM chat_runs WHERE CAST(id AS VARCHAR) = ?", String.class, runId),
                    "the loser must not rewrite the terminal status");
            assertEquals("QUEUE_EXPIRED", jdbcTemplate.queryForObject(
                    "SELECT error_code FROM chat_runs WHERE CAST(id AS VARCHAR) = ?", String.class, runId),
                    "the first writer's code must survive");
            await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() ->
                    assertTrue(suppressionLines(appender).stream().anyMatch(line ->
                                    line.contains("runId=" + runId) && line.contains("errorCode=CHAT_IN_PROGRESS")),
                            "the guard's refusal must be logged as suppressed: " + suppressionLines(appender)));
            assertEquals(List.of(), suppressionLines(appender).stream()
                            .filter(line -> line.contains("errorCode=AGENT_UNAVAILABLE")).toList(),
                    "constraint 1: the drain must never terminalize TTL expiry");
        } finally {
            controllerLogger.detachAppender(appender);
            requestQueue.clear();
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }

    @Test
    void aRequestQueuedAfterTheRecoveryDrainAlreadyRanIsStillDelivered() throws Exception {
        requestQueue.clear();
        AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
        AGENT_AVAILABLE.set(true);
        healthMonitor.pollHealth();
        AGENT_AVAILABLE.set(false);
        healthMonitor.pollHealth();
        stubAgentSuccessReply();
        java.util.concurrent.CountDownLatch reachedTheQueueBranch = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch recoveryHasAlreadyRun = new java.util.concurrent.CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
            reachedTheQueueBranch.countDown();
            assertTrue(recoveryHasAlreadyRun.await(15, java.util.concurrent.TimeUnit.SECONDS),
                    "the recovery must happen while this submit is still persisting");
            return invocation.callRealMethod();
        }).when(chatSubmissionService).persistRunStatus(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("queued"));
        String idempotencyKey = "queue-after-recovery-" + UUID.randomUUID();
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Queued while the recovery already ran",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId,
                "branchId", branchId);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        java.util.concurrent.CompletableFuture<ResponseEntity<Map>> pending =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> restClient.exchange(
                        baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class));
        try {
            assertTrue(reachedTheQueueBranch.await(20, java.util.concurrent.TimeUnit.SECONDS),
                    "the submit must reach the queued branch");
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
            recoveryHasAlreadyRun.countDown();
            ResponseEntity<Map> response = pending.get(20, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
            assertEquals("queued", response.getBody().get("status"));
            String queuedRunId = chatRunRepository
                    .findByUserIdAndSessionIdAndIdempotencyKey(userId, sessionId, idempotencyKey)
                    .orElseThrow().getId().toString();
            await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() -> {
                assertEquals(1, jdbcTemplate.queryForObject(
                                "SELECT count(*) FROM messages WHERE CAST(run_id AS VARCHAR) = ? AND role = 'ASSISTANT'",
                                Integer.class, queuedRunId),
                        "a request parked after the recovery drain must still be delivered");
                assertEquals("succeeded", jdbcTemplate.queryForObject(
                                "SELECT status FROM chat_runs WHERE CAST(id AS VARCHAR) = ?", String.class, queuedRunId),
                        "the wedged run must not stay queued forever");
            });
        } finally {
            recoveryHasAlreadyRun.countDown();
            org.mockito.Mockito.doCallRealMethod().when(chatSubmissionService)
                    .persistRunStatus(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }

    @Test
    void chat_queuedRunIsRedeliveredAfterTheAgentRecovers() {
        requestQueue.clear();
        AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
        AGENT_AVAILABLE.set(true);
        healthMonitor.pollHealth();
        AGENT_AVAILABLE.set(false);
        healthMonitor.pollHealth();
        stubAgentSuccessReply();
        String idempotencyKey = "queue-redeliver-" + UUID.randomUUID();
        try {
            Map<String, Object> request = Map.of(
                    "sessionId", sessionId,
                    "content", "Deliver this after the agent recovers",
                    "toParticipantIds", List.of(primaryParticipantId()),
                    "workspaceId", workspaceId,
                    "userId", userId,
                    "branchId", branchId);
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(authToken);
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("Idempotency-Key", idempotencyKey);
            ResponseEntity<Map> response = restClient.exchange(
                    baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
            assertEquals("queued", response.getBody().get("status"),
                    "agent down + llmReady ⇒ the run is parked for transport recovery");
            String queuedRunId = chatRunRepository
                    .findByUserIdAndSessionIdAndIdempotencyKey(userId, sessionId, idempotencyKey)
                    .orElseThrow().getId().toString();
            assertEquals(1, requestQueue.size(), "the request must be parked exactly once");
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
            await().atMost(java.time.Duration.ofSeconds(20)).untilAsserted(() -> {
                assertEquals(1, jdbcTemplate.queryForObject(
                                "SELECT count(*) FROM messages WHERE CAST(run_id AS VARCHAR) = ? AND role = 'ASSISTANT'",
                                Integer.class, queuedRunId),
                        "the queued run must be redelivered to the agent after recovery");
                Map<String, Object> row = jdbcTemplate.queryForMap(
                        "SELECT status, error_code FROM chat_runs WHERE CAST(id AS VARCHAR) = ?", queuedRunId);
                assertEquals("succeeded", row.get("status"),
                        "a redelivered run must finish succeeded, not failed/CHAT_IN_PROGRESS");
                assertNull(row.get("error_code"),
                        "no error code may be attached to a run that was actually delivered");
                assertEquals(0, jdbcTemplate.queryForObject(
                                "SELECT count(*) FROM chat_run_history WHERE CAST(run_id AS VARCHAR) = ? "
                                        + "AND (to_status = 'failed' OR error_code IS NOT NULL)",
                                Integer.class, queuedRunId),
                        "the CHAT_IN_PROGRESS terminal must never be written for this run");
            });
            assertEquals(0, requestQueue.size(), "the drain must consume the queue, not be cleared by the test");
        } finally {
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }

    @Test
    void chat_repeatedIdempotencyKeyDoesNotStartSecondRun() throws IOException, InterruptedException {
        AtomicReference<Integer> agentCalls = new AtomicReference<>(0);
        UUID inboxId = UUID.randomUUID();
        UUID childSessionId = UUID.randomUUID();
        UUID childRunId = UUID.randomUUID();
        String inboxPayload = "{\"sessionId\":\"" + childSessionId + "\",\"runId\":\"" + childRunId
                + "\",\"state\":\"success\"}";
        jdbcTemplate.update("INSERT INTO inbox (id, to_session_id, type, ref, payload_pointer, created_at) "
                        + "VALUES (?, ?, 'child_terminal', ?, CAST(? AS JSONB), CURRENT_TIMESTAMP)",
                inboxId, UUID.fromString(sessionId), childRunId, inboxPayload);
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            agentCalls.updateAndGet(value -> value + 1);
            byte[] body = ("event: token\ndata: {\"content\":\"once\"}\n\n"
                    + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Idempotent message",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", "idempotency-test-key");
        ResponseEntity<Map> first = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        ResponseEntity<Map> second = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, first.getStatusCode());
        assertEquals(HttpStatus.ACCEPTED, second.getStatusCode());
        assertEquals(first.getBody().get("runId"), second.getBody().get("runId"));
        assertEquals(ChatRun.ORIGIN_USER_SUBMISSION, first.getBody().get("origin"));
        assertEquals(ChatRun.ORIGIN_USER_SUBMISSION, second.getBody().get("origin"));
        assertFalse(first.getBody().containsKey("operationId"));
        assertFalse(second.getBody().containsKey("operationId"));
        assertEquals(first.getBody().get("runId"), jdbcTemplate.queryForObject(
                "SELECT injected_run_id::text FROM inbox WHERE id = ?", String.class, inboxId),
                "the first parent Run must claim the pending Inbox row");
        await().during(1, TimeUnit.SECONDS).atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(1, agentCalls.get()));
        assertEquals("succeeded", chatRunRepository.findById(UUID.fromString((String) first.getBody().get("runId"))).orElseThrow().getStatus());
        assertEquals(first.getBody().get("runId"), jdbcTemplate.queryForObject(
                "SELECT injected_run_id::text FROM inbox WHERE id = ?", String.class, inboxId),
                "an idempotency replay returns the original Run and never transfers its Inbox claim");
        Map<String, Object> otherBranchRequest = new LinkedHashMap<>(request);
        otherBranchRequest.put("branchId", UUID.randomUUID().toString());
        ResponseEntity<Map> branchConflict = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(otherBranchRequest, headers), Map.class);
        assertEquals(HttpStatus.CONFLICT, branchConflict.getStatusCode());
        assertEquals("IDEMPOTENCY_KEY_CONFLICT", branchConflict.getBody().get("code"));
        Map<String, Object> conflictingRequest = Map.of(
                "sessionId", sessionId,
                "content", "A different payload",
                "workspaceId", workspaceId,
                "userId", userId
        );
        ResponseEntity<Map> conflict = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(conflictingRequest, headers), Map.class);
        assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
        assertEquals("IDEMPOTENCY_KEY_CONFLICT", conflict.getBody().get("code"));
    }

    @Test
    void publicChatDoesNotReplaySpawnRun() {
        String key = UUID.randomUUID().toString();
        ChatRun spawnRun = new ChatRun(UUID.randomUUID().toString(), sessionId, userId, workspaceId,
                key, "same-request-hash", "provider", "model", "workspace", "accepted");
        spawnRun.setOrigin(ChatRun.ORIGIN_SPAWN);
        chatRunRepository.saveAndFlush(spawnRun);
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Same payload",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("IDEMPOTENCY_KEY_CONFLICT", response.getBody().get("code"));
        assertEquals("Idempotency-Key belongs to a derived run", response.getBody().get("detail"));
    }

    @Test
    void chat_toolEventsCreateOperationRecordAndAgentAttempt() throws IOException, InterruptedException {
        String toolCallId = UUID.randomUUID().toString();
        String sseBody = "event: tool_call\ndata: {\"type\":\"tool_call\",\"tool\":\"read_file\",\"arguments\":{\"path\":\"README.md\"},\"run_id\":\""
                + toolCallId + "\"}\n\n"
                + "event: tool_result\ndata: {\"type\":\"tool_result\",\"tool\":\"read_file\",\"result\":\"content\",\"run_id\":\""
                + toolCallId + "\"}\n\n"
                + "event: token\ndata: {\"content\":\"done\"}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
            exchange.sendResponseHeaders(200, sseBody.getBytes(StandardCharsets.UTF_8).length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(sseBody.getBytes(StandardCharsets.UTF_8));
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Read a file",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        pollMessages(5000);
        String runId = acceptedRunId(response);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM mcp_invocations WHERE run_id = CAST(? AS UUID) "
                            + "AND tool_call_id = CAST(? AS UUID) AND source = 'agent'",
                    Integer.class, runId, toolCallId));
            assertEquals("completed", jdbcTemplate.queryForObject(
                    "SELECT status FROM mcp_invocations WHERE run_id = CAST(? AS UUID) "
                            + "AND tool_call_id = CAST(? AS UUID)",
                    String.class, runId, toolCallId));
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM mcp_attempts a JOIN mcp_invocations i ON a.invocation_id = i.id "
                            + "WHERE i.run_id = CAST(? AS UUID) AND i.tool_call_id = CAST(? AS UUID) "
                            + "AND a.stage = 'agent_tool' AND a.status = 'succeeded'",
                    Integer.class, runId, toolCallId));
        });
    }

    @Test
    void chat_whenAgentStreamEndsWithoutDone_marksRunAmbiguousAndDoesNotRetry() throws IOException, InterruptedException {
        AtomicReference<Integer> agentCalls = new AtomicReference<>(0);
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            agentCalls.updateAndGet(value -> value + 1);
            byte[] body = "event: token\ndata: {\"content\":\"possibly charged\"}\n\n"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        String idempotencyKey = "ambiguous-stream-key";
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "May have executed",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", idempotencyKey);
        ResponseEntity<Map> first = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, first.getStatusCode());
        List<Message> messages = pollMessages(5000);
        assertTrue(messages.stream().anyMatch(message -> "possibly charged".equals(message.getContent())));
        String ambiguousRunId = (String) first.getBody().get("runId");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun settled = chatRunRepository.findById(UUID.fromString(ambiguousRunId)).orElseThrow();
            assertEquals("ambiguous", settled.getStatus());
            assertEquals("ambiguous", settled.getTerminalOutcome());
        });
        ResponseEntity<Map> duplicate = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, duplicate.getStatusCode());
        assertEquals(first.getBody().get("runId"), duplicate.getBody().get("runId"));
        assertEquals(1, agentCalls.get());
    }

    @Test
    void chat_providerStreamErrorPersistsDurableAmbiguousTerminalWithStableErrorCode()
            throws IOException {
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            byte[] body = ("event: error\n"
                    + "data: {\"code\":\"LLM_PROVIDER_UNREACHABLE\",\"outcome\":\"ambiguous\"}\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "provider stream error",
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
        String runId = acceptedRunId(response);
        assertEquals(runId, jdbcTemplate.queryForObject(
                "SELECT CAST(id AS VARCHAR) FROM chat_runs WHERE CAST(id AS UUID) = CAST(? AS UUID)",
                String.class, runId),
                "the 202 runId must name the durable chat_runs row");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun settled = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("ambiguous", settled.getStatus());
            assertEquals("ambiguous", settled.getTerminalOutcome());
            assertEquals("LLM_PROVIDER_UNREACHABLE", settled.getErrorCode());
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID) "
                            + "AND event_type = 'terminal' AND to_status = 'ambiguous' "
                            + "AND terminal_outcome = 'ambiguous' "
                            + "AND error_code = 'LLM_PROVIDER_UNREACHABLE'",
                    Integer.class, runId),
                    "the provider failure must persist one ambiguous terminal history row");
            assertEquals(0, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID) "
                            + "AND to_status = 'succeeded'",
                    Integer.class, runId),
                    "a provider stream error must never be recorded as succeeded");
        });
    }

    @Test
    void chat_forwardsAttachmentsToAgent() throws IOException, InterruptedException {
        FileStorageService.ChatAttachment file = ChatAttachmentTestData.draft(
                fileStorageService, fileBindingService,
                UUID.fromString(userId), UUID.fromString(workspaceId),
                UUID.fromString(sessionId), "agent.png", "image/png",
                "img".getBytes());
        final String[] capturedBody = new String[1];
        final String[] capturedUserId = new String[1];
        final String[] capturedWorkspaceId = new String[1];
        final String[] capturedSessionId = new String[1];
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                capturedBody[0] = new String(exchange.getRequestBody().readAllBytes());
                capturedUserId[0] = exchange.getRequestHeaders().getFirst("X-User-Id");
                capturedWorkspaceId[0] = exchange.getRequestHeaders().getFirst("X-Workspace-Id");
                capturedSessionId[0] = exchange.getRequestHeaders().getFirst("X-Session-Id");
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write("data: {\"content\":\"ok\"}\n\n".getBytes());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Please analyze",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId,
                "attachments", List.of(file.fileId())
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<Map<String, Object>> entity = chatEntity(request, headers);
        restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST, entity, Map.class);
        long deadline = System.currentTimeMillis() + 5000;
        while (capturedBody[0] == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
        }
        assertNotNull(capturedBody[0], "Agent request body should be captured");
        Map<String, Object> agentRequest = objectMapper.readValue(capturedBody[0], Map.class);
        assertTrue(agentRequest.containsKey("attachments"));
        List<Map<String, Object>> attachments = (List<Map<String, Object>>) agentRequest.get("attachments");
        assertEquals(1, attachments.size());
        assertEquals(file.fileId().toString(), attachments.get(0).get("fileId"));
        assertEquals("/api/v1/files/" + file.fileId(), attachments.get(0).get("url"));
        assertEquals(userId, agentRequest.get("userId"));
        assertEquals(userId, capturedUserId[0]);
        assertEquals(workspaceId, agentRequest.get("workspaceId"));
        assertEquals(workspaceId, capturedWorkspaceId[0]);
        assertEquals(sessionId, capturedSessionId[0]);
    }

    @Test
    void chat_preservesAttachmentNotFoundAndOwnershipErrors() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("sessionId", sessionId);
        request.put("content", "Attachment ownership check");
        request.put("workspaceId", workspaceId);
        request.put("userId", userId);
        request.put("attachments", List.of(UUID.randomUUID().toString()));
        ResponseEntity<Map> missing = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, missing.getStatusCode());
        assertEquals("ATTACHMENT_NOT_FOUND", missing.getBody().get("code"));
        com.cc01cc.p.xihe.cp.chat.entity.Session otherSession =
                new com.cc01cc.p.xihe.cp.chat.entity.Session(workspaceId, userId, "Other session");
        otherSession.setId(UUID.randomUUID());
        otherSession.setConfigSnapshot(objectMapper.createObjectNode());
        UUID otherSessionId = sessionRepository.saveAndFlush(otherSession).getId();
        FileStorageService.ChatAttachment otherSessionFile = ChatAttachmentTestData.textDraft(
                fileStorageService, fileBindingService,
                UUID.fromString(userId), UUID.fromString(workspaceId), otherSessionId,
                "other-session.txt");
        request.put("attachments", List.of(otherSessionFile.fileId().toString()));
        ResponseEntity<Map> forbidden = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatusCode());
        assertEquals("FORBIDDEN", forbidden.getBody().get("code"));
    }

    @Test
    void chat_rejectsInvalidToolTimeoutsBeforeAnyRunSideEffect() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        for (Object bad : List.of(86400, 601, 31, 0, -5, "abc", 12.5)) {
            Map<String, Object> request = new java.util.HashMap<>();
            request.put("sessionId", sessionId);
            request.put("content", "run a long command");
            request.put("toolTimeouts", Map.of("execute_command", bad));
            ResponseEntity<Map> response = restClient.exchange(
                    baseUrl + "/api/v1/chat", HttpMethod.POST,
                    chatEntity(request, headers), Map.class);
            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(), "value " + bad);
            assertEquals("INVALID_REQUEST", response.getBody().get("code"), "value " + bad);
        }
        Map<String, Object> wrongType = new java.util.HashMap<>();
        wrongType.put("sessionId", sessionId);
        wrongType.put("content", "run a long command");
        wrongType.put("toolTimeouts", List.of(20));
        ResponseEntity<Map> wrongTypeResponse = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(wrongType, headers), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, wrongTypeResponse.getStatusCode());
        assertEquals("INVALID_REQUEST", wrongTypeResponse.getBody().get("code"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void chat_forwardsPerCallToolTimeoutsToAgentPayload() throws IOException, InterruptedException {
        final String[] capturedBody = new String[1];
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            try {
                capturedBody[0] = new String(exchange.getRequestBody().readAllBytes());
                exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write("event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n"
                            .getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "run a long command",
                "toParticipantIds", List.of(primaryParticipantId()),
                "toolMode", "workspace",
                "toolTimeouts", Map.of("execute_command", 20));
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(request, headers), Map.class);
        long deadline = System.currentTimeMillis() + 5000;
        while (capturedBody[0] == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
        }
        assertNotNull(capturedBody[0], "Agent request body should be captured");
        Map<String, Object> agentRequest = objectMapper.readValue(capturedBody[0], Map.class);
        assertFalse(agentRequest.containsKey("parentRunId"),
                "PLAN-0660 T5.16: a root Run must not claim a parent Run on the wire");
        Map<String, Object> waits = (Map<String, Object>) agentRequest.get("toolWaits");
        Map<String, Object> origins = (Map<String, Object>) agentRequest.get("toolWaitOrigins");
        Map<String, Object> rawTimeouts = (Map<String, Object>) agentRequest.get("toolTimeouts");
        assertNotNull(waits, "payload must carry toolWaits");
        assertEquals(24, ((Number) waits.get("execute_command")).intValue(),
                "Agent wait = per-call 20 + 4");
        assertEquals("per-call", origins.get("execute_command"));
        assertEquals(20, ((Number) rawTimeouts.get("execute_command")).intValue(),
                "raw per-call value travels for the inbound header");
    }

    @Test
    void dispatchPayloadCarriesParentRunIdOnlyForChildRuns() {
        Map<String, Object> rootRequest = new LinkedHashMap<>();
        ChatController.putParentRunId(rootRequest, null);
        ChatController.putParentRunId(rootRequest, "  ");
        assertFalse(rootRequest.containsKey("parentRunId"),
                "a root Run must not claim a parent Run");
        String parentRunId = UUID.randomUUID().toString();
        Map<String, Object> childRequest = new LinkedHashMap<>();
        ChatController.putParentRunId(childRequest, parentRunId);
        assertEquals(parentRunId, childRequest.get("parentRunId"));
    }
}
