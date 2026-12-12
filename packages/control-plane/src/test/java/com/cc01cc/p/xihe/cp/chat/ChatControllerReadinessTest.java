package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import com.cc01cc.p.xihe.cp.support.TestRestClient;
import com.cc01cc.p.xihe.cp.auth.AuthResponse;
import com.cc01cc.p.xihe.cp.auth.RegisterRequest;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.integration.TestDataFactory;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

class ChatControllerReadinessTest extends ChatControllerTestBase {
    @Test
    void userQuestionRelayStoresTheRowAndKeepsTheBodyOffTheSessionStream() {
        String questionBody = "which branch should I rebase onto?";
        UUID runUuid = UUID.randomUUID();
        chatRunRepository.saveAndFlush(new ChatRun(runUuid.toString(), sessionId, userId, workspaceId,
                "idem-" + UUID.randomUUID(), "hash", "openai", "gpt-test", "workspace", "streaming"));
        ReflectionTestUtils.invokeMethod(chatController, "dispatchRelayedEvent", sessionId,
                "session_question_asked", "{\"question\":\"" + questionBody + "\"}", runUuid.toString(),
                "req-uq-1", userId, workspaceId, null);
        var pending = userQuestionRepository.findByRunIdAndStateIn(runUuid,
                List.of(com.cc01cc.p.xihe.cp.auth.entity.UserQuestion.STATE_PENDING));
        assertEquals(1, pending.size(), "the relay writes exactly one durable question");
        assertEquals(questionBody, pending.getFirst().getPrompt());
        assertEquals(userId, pending.getFirst().getAddresseeUserId().toString(),
                "the addressee is the run owner (v1)");
        org.mockito.Mockito.verify(sseEmitterManager, org.mockito.Mockito.never())
                .send(eq(sessionId), eq("session_question_asked"), any(), any());
        ReflectionTestUtils.invokeMethod(chatController, "dispatchRelayedEvent", sessionId,
                "session_question_asked", "{\"question\":\"second question\"}", runUuid.toString(),
                "req-uq-2", userId, workspaceId, null);
        assertEquals(1, userQuestionRepository.findByRunIdAndStateIn(runUuid,
                        List.of(com.cc01cc.p.xihe.cp.auth.entity.UserQuestion.STATE_PENDING)).size(),
                "QUESTION_ALREADY_PENDING is refused at the relay instead of duplicating the row");
    }

    @Test
    void sessionMonitor_returnsAggregateWithHistoryAndReadiness() throws IOException {
        String sseBody = "event: token\ndata: {\"content\":\"hi\"}\n\n"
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
                "content", "Monitor aggregate",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> submitted = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, submitted.getStatusCode());
        String runId = (String) submitted.getBody().get("runId");
        await().atMost(10, TimeUnit.SECONDS).until(() ->
                "succeeded".equals(chatRunRepository.findById(UUID.fromString(runId)).orElseThrow().getStatus()));
        ResponseEntity<Map> monitor = restClient.exchange(
                baseUrl + "/api/v1/chat/sessions/" + sessionId + "/monitor",
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, monitor.getStatusCode());
        Map<String, Object> body = monitor.getBody();
        assertNotNull(body.get("generatedAt"));
        Map<String, Object> sessionView = (Map<String, Object>) body.get("session");
        assertEquals(sessionId, sessionView.get("id"));
        assertEquals(chatConnection().getId().toString(), sessionView.get("providerConnectionId"));
        List<Map<String, Object>> activity = (List<Map<String, Object>>) body.get("activity");
        assertTrue(activity.isEmpty(), "terminal run must not stay in the activity block");
        Map<String, Object> history = (Map<String, Object>) body.get("history");
        assertEquals(20, history.get("windowSize"));
        assertEquals(Map.of("success", 1), history.get("counts"));
        List<Map<String, Object>> recent = (List<Map<String, Object>>) history.get("recent");
        assertEquals(1, recent.size());
        assertEquals(runId, recent.getFirst().get("runId"));
        assertEquals("success", recent.getFirst().get("terminalOutcome"));
        Map<String, Object> readiness = (Map<String, Object>) body.get("readiness");
        Map<String, Object> connection = (Map<String, Object>) readiness.get("connection");
        assertNotNull(connection, "bound session must expose its connection fact");
        assertEquals("READY", connection.get("status"));
        Map<String, Object> agent = (Map<String, Object>) readiness.get("agent");
        assertEquals("ready", agent.get("llmReady"));
        Map<String, Object> lastObserved = (Map<String, Object>) readiness.get("lastObservedRun");
        assertEquals(runId, lastObserved.get("runId"));
    }

    @Test
    void runAttempts_relaysTelemetryDurablyAndServesReadSurface() {
        String attempt1 = UUID.randomUUID().toString();
        String attempt2 = UUID.randomUUID().toString();
        String attempt3 = UUID.randomUUID().toString();
        String sseBody = "event: transport_progress\ndata: {\"requestId\":\"r1\",\"runId\":\"not-trusted\","
                + "\"attemptId\":\"" + attempt1 + "\",\"seq\":1,\"stage\":\"attempt_started\","
                + "\"startedAt\":\"2026-10-14T01:00:00Z\",\"elapsedMs\":0}\n\n"
                + "event: transport_progress\ndata: {\"requestId\":\"r1\",\"attemptId\":\"" + attempt1 + "\","
                + "\"seq\":1,\"stage\":\"first_chunk\",\"startedAt\":\"2026-10-14T01:00:00Z\",\"elapsedMs\":83}\n\n"
                + "event: transport_progress\ndata: {\"attemptId\":\"" + attempt1 + "\","
                + "\"seq\":1,\"stage\":\"attempt_finished\",\"startedAt\":\"2026-10-14T01:00:00Z\",\"elapsedMs\":2000}\n\n"
                + "event: transport_attempt\ndata: {\"requestId\":\"r1\",\"attemptId\":\"" + attempt1 + "\","
                + "\"seq\":1,\"startedAt\":\"2026-10-14T01:00:00Z\",\"endedAt\":\"2026-10-14T01:00:02Z\","
                + "\"durationMs\":2000,\"outcome\":\"success\",\"errorCode\":null,"
                + "\"firstChunkMs\":83,\"chunkCount\":5,\"uploadBytes\":null,\"downloadBytes\":null}\n\n"
                + "event: transport_progress\ndata: {\"attemptId\":\"" + attempt2 + "\","
                + "\"seq\":2,\"stage\":\"attempt_started\",\"startedAt\":\"2026-10-14T01:00:03Z\",\"elapsedMs\":0}\n\n"
                + "event: transport_attempt\ndata: {\"attemptId\":\"" + attempt2 + "\","
                + "\"seq\":2,\"startedAt\":\"2026-10-14T01:00:03Z\",\"endedAt\":\"2026-10-14T01:00:04Z\","
                + "\"durationMs\":900,\"outcome\":\"error\",\"errorCode\":429,"
                + "\"firstChunkMs\":null,\"chunkCount\":0}\n\n"
                + "event: transport_progress\ndata: {\"attemptId\":\"" + attempt3 + "\","
                + "\"seq\":3,\"stage\":\"attempt_started\",\"startedAt\":\"2026-10-14T01:00:05Z\",\"elapsedMs\":0}\n\n"
                + "event: transport_progress\ndata: {\"attemptId\":\"" + attempt3 + "\","
                + "\"seq\":3,\"stage\":\"first_chunk\",\"startedAt\":\"2026-10-14T01:00:05Z\",\"elapsedMs\":140}\n\n"
                + "event: transport_progress\ndata: {\"attemptId\":\"broken\"}\n\n"
                + "event: token\ndata: {\"content\":\"hi\"}\n\n"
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
                "content", "Transport telemetry",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> submitted = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, submitted.getStatusCode());
        String runId = (String) submitted.getBody().get("runId");
        await().atMost(10, TimeUnit.SECONDS).until(() -> {
            ResponseEntity<Map> polled = restClient.exchange(
                    baseUrl + "/api/v1/chat/runs/" + runId + "/attempts", HttpMethod.GET,
                    new HttpEntity<>(headers), Map.class);
            if (polled.getStatusCode() != HttpStatus.OK) {
                return false;
            }
            List<Map<String, Object>> rows = (List<Map<String, Object>>) polled.getBody().get("attempts");
            return rows.size() == 3 && "partial".equals(rows.get(2).get("outcome"));
        });
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + runId + "/attempts", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(runId, response.getBody().get("runId"));
        List<Map<String, Object>> rows = (List<Map<String, Object>>) response.getBody().get("attempts");
        assertEquals(3, rows.size());
        Map<String, Object> first = rows.get(0);
        assertEquals(attempt1, first.get("attemptId"));
        assertEquals(1, ((Number) first.get("seq")).intValue());
        assertEquals("terminal", first.get("status"));
        assertEquals("success", first.get("outcome"));
        assertEquals(2000, ((Number) first.get("durationMs")).intValue());
        assertEquals(83, ((Number) first.get("firstChunkMs")).intValue());
        assertEquals(5, ((Number) first.get("chunkCount")).intValue());
        assertNull(first.get("errorCode"));
        assertNull(first.get("uploadBytes"));
        assertNull(first.get("downloadBytes"));
        assertEquals("attempt_finished", first.get("lastProgressStage"));
        Map<String, Object> second = rows.get(1);
        assertEquals("error", second.get("outcome"));
        assertEquals(429, ((Number) second.get("errorCode")).intValue());
        Map<String, Object> third = rows.get(2);
        assertEquals(attempt3, third.get("attemptId"));
        assertEquals("terminal", third.get("status"));
        assertEquals("partial", third.get("outcome"));
        assertNull(third.get("durationMs"));
        assertNull(third.get("chunkCount"));
        assertEquals("first_chunk", third.get("lastProgressStage"));
        assertEquals(140, ((Number) third.get("lastProgressElapsedMs")).intValue());
        ChatRun persisted = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
        assertEquals(persisted.getProvider(), first.get("provider"));
        assertEquals(persisted.getModel(), first.get("model"));
        assertEquals(persisted.getProviderConnectionId(), first.get("connectionId"));
        Map<String, Object> aggregate = (Map<String, Object>) response.getBody().get("aggregate");
        assertEquals(3, ((Number) aggregate.get("attemptCount")).intValue());
        assertEquals(1, ((Number) aggregate.get("failedCount")).intValue());
        assertEquals(1, ((Number) aggregate.get("partialCount")).intValue());
    }

    @Test
    void runAttempts_enforcesRunScopedAuthorization() {
        ResponseEntity<Map> unauthorized = restClient.getForEntity(
                baseUrl + "/api/v1/chat/runs/" + UUID.randomUUID() + "/attempts", Map.class);
        assertEquals(HttpStatus.UNAUTHORIZED, unauthorized.getStatusCode());
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        ResponseEntity<Map> unknown = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + UUID.randomUUID() + "/attempts", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.NOT_FOUND, unknown.getStatusCode());
        assertEquals("RUN_NOT_FOUND", unknown.getBody().get("code"));
        ResponseEntity<Map> malformed = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/not-a-uuid/attempts", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.NOT_FOUND, malformed.getStatusCode());
        assertEquals("RUN_NOT_FOUND", malformed.getBody().get("code"));
        User foreignOwner = userRepository.save(new User(
                "chat-ctrl-foreign-" + UUID.randomUUID() + "@test.com", "hash", "Foreign Owner"));
        ChatRun foreign = new ChatRun(UUID.randomUUID().toString(), sessionId,
                foreignOwner.getId().toString(), workspaceId, "foreign-" + UUID.randomUUID(),
                "hash-foreign", "custom-openai-compatible", "wire-model", "none", "running");
        foreign.setOrigin(ChatRun.ORIGIN_USER_SUBMISSION);
        chatRunRepository.saveAndFlush(foreign);
        ResponseEntity<Map> forbidden = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + foreign.getId() + "/attempts", HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatusCode());
        assertEquals("FORBIDDEN", forbidden.getBody().get("code"));
    }

    @Test
    void sessionMonitor_activityShowsNonTerminalRunWithLeaseExpiry() {
        Instant now = Instant.now();
        ChatRun running = new ChatRun(UUID.randomUUID().toString(), sessionId, userId, workspaceId,
                "monitor-running-" + UUID.randomUUID(), "hash-running", "custom-openai-compatible",
                "wire-model", "none", "running");
        running.setOrigin(ChatRun.ORIGIN_USER_SUBMISSION);
        running.setLeaseOwner("test-lease");
        running.setLeaseExpiresAt(now.minusSeconds(60));
        chatRunRepository.saveAndFlush(running);
        ChatRun terminal = new ChatRun(UUID.randomUUID().toString(), sessionId, userId, workspaceId,
                "monitor-terminal-" + UUID.randomUUID(), "hash-terminal", "custom-openai-compatible",
                "wire-model", "none", "succeeded");
        terminal.setOrigin(ChatRun.ORIGIN_USER_SUBMISSION);
        terminal.setTerminalOutcome("success");
        terminal.setTerminalAt(now);
        chatRunRepository.saveAndFlush(terminal);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        ResponseEntity<Map> monitor = restClient.exchange(
                baseUrl + "/api/v1/chat/sessions/" + sessionId + "/monitor",
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, monitor.getStatusCode());
        List<Map<String, Object>> activity = (List<Map<String, Object>>) monitor.getBody().get("activity");
        assertEquals(1, activity.size(), "only the non-terminal run belongs to activity");
        assertEquals(running.getId().toString(), activity.getFirst().get("runId"));
        assertEquals("running", activity.getFirst().get("status"));
        assertEquals(true, activity.getFirst().get("leaseExpired"));
        Map<String, Object> history = (Map<String, Object>) monitor.getBody().get("history");
        assertEquals(Map.of("success", 1), history.get("counts"));
        List<Map<String, Object>> recent = (List<Map<String, Object>>) history.get("recent");
        assertEquals(terminal.getId().toString(), recent.getFirst().get("runId"));
    }

    @Test
    void sessionMonitor_rejectsMalformedAndUnknownSessions() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        ResponseEntity<Map> malformed = restClient.exchange(
                baseUrl + "/api/v1/chat/sessions/not-a-uuid/monitor",
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, malformed.getStatusCode());
        assertEquals("INVALID_REQUEST", malformed.getBody().get("code"));
        ResponseEntity<Map> unknown = restClient.exchange(
                baseUrl + "/api/v1/chat/sessions/" + UUID.randomUUID() + "/monitor",
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.NOT_FOUND, unknown.getStatusCode());
        assertEquals("SESSION_NOT_FOUND", unknown.getBody().get("code"));
    }

    @Test
    void sessionMonitor_hidesSessionFromOtherUsers() {
        String email2 = "chat-ctrl-other-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        restClient.postForEntity(baseUrl + "/api/v1/auth/register",
                new RegisterRequest(email2, TestDataFactory.PASSWORD, "Other"), AuthResponse.class);
        User user2 = userRepository.findByEmail(email2).orElseThrow();
        Workspace ws2 = workspaceFixture.createOwnedWorkspace("chat-test-other", user2.getId().toString());
        workspaceFixture.bindWorkspaceRole(ws2.getId().toString(), user2.getId().toString(), WorkspaceRole.OWNER);
        String token2 = jwtTokenProvider.createAccessToken(
                user2.getId().toString(), email2, "USER", ws2.getId().toString(), 0);
        HttpHeaders headers2 = new HttpHeaders();
        headers2.setBearerAuth(token2);
        ResponseEntity<Map> foreign = restClient.exchange(
                baseUrl + "/api/v1/chat/sessions/" + sessionId + "/monitor",
                HttpMethod.GET, new HttpEntity<>(headers2), Map.class);
        assertEquals(HttpStatus.NOT_FOUND, foreign.getStatusCode());
        assertEquals("SESSION_NOT_FOUND", foreign.getBody().get("code"));
    }

    @Test
    void chat_whenNoEffectiveModelExists_returns503BeforePersisting() throws Exception {
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        session.setModelProvider(null);
        session.setModelName(null);
        session.setProviderConnectionId(null);
        session.setConnectionRevision(null);
        sessionRepository.saveAndFlush(session);
        AGENT_HEALTH.set("{\"status\":\"degraded\",\"liveness\":\"up\",\"llmReady\":\"missing_credentials\",\"configRevision\":\"test-revision\"}");
        try {
            healthMonitor.pollHealth();
            long before = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size();
            String primaryParticipantId = sessionParticipantService
                    .responderFor(UUID.fromString(sessionId), null).participantId().toString();
            Map<String, Object> request = Map.of(
                    "sessionId", sessionId,
                    "content", "This must not be persisted",
                    "toParticipantIds", List.of(primaryParticipantId),
                    "workspaceId", workspaceId,
                    "userId", userId
            );
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(authToken);
            headers.setContentType(MediaType.APPLICATION_JSON);
            var failure = org.junit.jupiter.api.Assertions.assertThrows(
                    org.springframework.web.client.HttpServerErrorException.ServiceUnavailable.class,
                    () -> restClient.exchange(
                            baseUrl + "/api/v1/chat", HttpMethod.POST,
                            chatEntity(request, headers), Map.class));
            Map body = objectMapper.readValue(failure.getResponseBodyAsString(), Map.class);
            assertEquals(503, failure.getStatusCode().value());
            assertEquals("LLM_NOT_CONFIGURED", body.get("code"));
            assertEquals("effective_model_missing", body.get("reason"));
            assertTrue(String.valueOf(body.get("detail")).contains("workspace/user/instance"),
                    "the diagnosis names the effective chain: " + body);
            assertEquals(before, messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size());
        } finally {
            AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }

    @Test
    void chat_whenAgentIsDownButAnEffectiveModelExists_queuesForTransportRecovery() {
        requestQueue.clear();
        AGENT_HEALTH.set("{\"status\":\"degraded\",\"liveness\":\"up\",\"llmReady\":\"missing_credentials\",\"configRevision\":\"test-revision\"}");
        try {
            healthMonitor.pollHealth();
            AGENT_AVAILABLE.set(false);
            healthMonitor.pollHealth();
            long before = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size();
            String primaryParticipantId = sessionParticipantService
                    .responderFor(UUID.fromString(sessionId), null).participantId().toString();
            Map<String, Object> request = Map.of(
                    "sessionId", sessionId,
                    "content", "Queue once the transport returns",
                    "toParticipantIds", List.of(primaryParticipantId),
                    "workspaceId", workspaceId,
                    "userId", userId
            );
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(authToken);
            headers.setContentType(MediaType.APPLICATION_JSON);
            TestRestClient noErrorClient = new TestRestClient();
            noErrorClient.setErrorHandler(new org.springframework.web.client.ResponseErrorHandler() {
                @Override
                public boolean hasError(org.springframework.http.client.ClientHttpResponse response) {
                    return false;
                }
            });
            ResponseEntity<Map> response = noErrorClient.exchange(
                    baseUrl + "/api/v1/chat", HttpMethod.POST,
                    chatEntity(request, headers), Map.class);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
            assertEquals("queued", response.getBody().get("status"));
            assertEquals("agent_down", response.getBody().get("reason"));
            ChatRun run = chatRunRepository.findById(UUID.fromString(String.valueOf(response.getBody().get("runId"))))
                    .orElseThrow();
            assertEquals("queued", run.getStatus());
            assertTrue(messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size() > before);
        } finally {
            AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }

    @Test
    void chat_usesAUserLayerProfileWhenAgentHealthOnlyReportsTheInstanceLayerMissing() {
        Session unbound = new Session(workspaceId, userId, "Personal default");
        unbound.setId(UUID.randomUUID());
        unbound.setConfigSnapshot(objectMapper.createObjectNode());
        var connection = chatConnection();
        var templateRef = apiRequestTemplates.builtinRef(
                connection.getApiTypeId(), connection.getApiTypeVersion());
        unbound.setContextTemplateLayer(templateRef.path("layer").asText());
        unbound.setContextTemplateId(UUID.fromString(templateRef.path("templateId").asText()));
        unbound.setContextTemplateVersion(templateRef.path("version").asInt());
        sessionRepository.saveAndFlush(unbound);
        bindPrimaryParticipant(unbound.getId().toString(), sessionPrincipal.getId().toString());
        String unboundBranchId = branchPathService.ensureRootBranchId(unbound.getId().toString());
        configService.putLayer("user", "model-config",
                Map.of("profile", "{\"providerId\":\"" + connection.getProviderId()
                        + "\",\"connectionKey\":\"" + connection.getConnectionKey()
                        + "\",\"model\":\"wire-model\"}"),
                "test", UUID.fromString(userId), null);
        AGENT_HEALTH.set("{\"status\":\"degraded\",\"liveness\":\"up\",\"llmReady\":\"missing_credentials\",\"configRevision\":\"test-revision\"}");
        try {
            healthMonitor.pollHealth();
            String primaryParticipantId = sessionParticipantService
                    .responderFor(unbound.getId(), null).participantId().toString();
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(authToken);
            headers.setContentType(MediaType.APPLICATION_JSON);
            ResponseEntity<Map> response = restClient.exchange(
                    baseUrl + "/api/v1/chat", HttpMethod.POST,
                    chatEntity(Map.of(
                            "sessionId", unbound.getId().toString(),
                            "branchId", unboundBranchId,
                            "content", "Use my personal provider",
                            "toParticipantIds", List.of(primaryParticipantId),
                            "workspaceId", workspaceId,
                            "userId", userId), headers), Map.class);
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(), String.valueOf(response.getBody()));
            ChatRun run = chatRunRepository.findById(UUID.fromString(String.valueOf(response.getBody().get("runId"))))
                    .orElseThrow();
            assertEquals(connection.getProviderId(), run.getProvider());
            assertEquals("wire-model", run.getModel());
            assertEquals(connection.getId().toString(), run.getProviderConnectionId());
        } finally {
            AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }

    @Test
    void chat_whenTransportFailsAfterReadyQueuesAndPersistsQueuedRunStatus() {
        requestQueue.clear();
        AGENT_HEALTH.set("{\"status\":\"ok\",\"liveness\":\"up\",\"llmReady\":\"ready\",\"configRevision\":\"test-revision\"}");
        AGENT_AVAILABLE.set(true);
        healthMonitor.pollHealth();
        AGENT_AVAILABLE.set(false);
        healthMonitor.pollHealth();
        String idempotencyKey = "transport-queue-status-" + UUID.randomUUID();
        try {
            Map<String, Object> request = Map.of(
                    "sessionId", sessionId,
                    "content", "Queue after a transport-only failure",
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
            assertEquals("queued", response.getBody().get("status"));
            ChatRun run = chatRunRepository.findByUserIdAndSessionIdAndIdempotencyKey(
                    userId, sessionId, idempotencyKey).orElseThrow();
            assertEquals("queued", run.getStatus());
            assertEquals(run.getId().toString(), response.getBody().get("runId"));
            assertEquals(1, requestQueue.size());
        } finally {
            requestQueue.clear();
            AGENT_AVAILABLE.set(true);
            healthMonitor.pollHealth();
        }
    }
}
