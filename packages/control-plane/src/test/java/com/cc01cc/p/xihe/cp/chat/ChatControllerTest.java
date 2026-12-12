package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentTestData;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

class ChatControllerTest extends ChatControllerTestBase {
    @Test
    void chatRagWithoutProfileFailsDurablyBeforeAgentDispatch() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        var snapshot = (tools.jackson.databind.node.ObjectNode) apiRequestTemplates.admissionSnapshot(session);
        ((tools.jackson.databind.node.ObjectNode) snapshot.path("template")).put("bodySource", """
                {"model":"${xh.model}","messages":[{"role":"user","content":"${xh.rag_context}"}]}
                """);
        doReturn(snapshot).when(apiRequestTemplates).admissionSnapshot(any(Session.class));
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST,
                chatEntity(Map.of("sessionId", sessionId, "content", "query",
                        "toParticipantIds", List.of(primaryParticipantId()),
                        "workspaceId", workspaceId, "userId", userId), headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("RAG_PROFILE_UNAVAILABLE", run.getErrorCode());
        });
        assertEquals(0, calls.get());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID)", Integer.class, runId));
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("error"), any(), eq(primaryParticipantId()));
    }

    @Test
    void chatWithoutStableAgentPrincipalPersistsMessageOnlyInsteadOfCreatingRun() {
        sessionParticipantRepository.findBySessionIdOrderByOrderIndexAsc(UUID.fromString(sessionId))
                .forEach(sessionParticipantRepository::delete);
        sessionParticipantRepository.flush();
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "content", "Must not create an Agent run",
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
        Map body = response.getBody();
        java.util.Objects.requireNonNull(body);
        assertEquals("message_only", body.get("status"));
        assertNull(body.get("runId"));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?", Integer.class, sessionId));
        assertEquals(1, messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size(),
                "the ordinary message is still persisted");
        assertFalse(mcpInvocationRepository.existsBySessionId(sessionId));
    }

    @Test
    void chatRequiresExplicitBranchId() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST,
                new HttpEntity<>(Map.of("sessionId", sessionId, "content", "missing branch"), headers), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("INVALID_REQUEST", response.getBody().get("code"));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?", Integer.class, sessionId));
    }

    @Test
    void transientFollowUpAdmissionFailureSchedulesOneBoundedRetry() {
        AtomicReference<Runnable> retryCallback = new AtomicReference<>();
        ScheduledFuture<?> scheduled = Mockito.mock(ScheduledFuture.class);
        Mockito.doAnswer(invocation -> {
            retryCallback.set(invocation.getArgument(0));
            return scheduled;
        }).when(taskScheduler).schedule(Mockito.any(Runnable.class), Mockito.any(java.time.Instant.class));
        Mockito.doThrow(new IllegalStateException("temporary admission failure"))
                .when(followUpQueueService).admitHead(Mockito.eq(sessionId), Mockito.any());
        chatController.onFollowUpQueueWakeup(new FollowUpQueueWakeupEvent(sessionId));
        assertNotNull(retryCallback.get(), "a durable queued head should get one scheduled retry");
        retryCallback.get().run();
        Mockito.verify(followUpQueueService, Mockito.times(2))
                .admitHead(Mockito.eq(sessionId), Mockito.any());
        Mockito.verify(taskScheduler, Mockito.times(1))
                .schedule(Mockito.any(Runnable.class), Mockito.any(java.time.Instant.class));
    }

    @Test
    void failedFollowUpAdmissionSchedulesOneBoundedRetryAfterReleasingReservation() {
        AtomicReference<Runnable> retryCallback = new AtomicReference<>();
        ScheduledFuture<?> scheduledFuture = Mockito.mock(ScheduledFuture.class);
        Mockito.doAnswer(invocation -> {
            retryCallback.set(invocation.getArgument(0));
            return scheduledFuture;
        }).when(taskScheduler).schedule(Mockito.any(Runnable.class), Mockito.any(java.time.Instant.class));
        Mockito.doThrow(new IllegalStateException("temporary admission failure"))
                .when(followUpQueueService).admitHead(Mockito.eq(sessionId), Mockito.any());
        chatController.onFollowUpQueueWakeup(new FollowUpQueueWakeupEvent(sessionId));
        assertNotNull(retryCallback.get(), "the failed durable queue head must get one scheduled re-wakeup");
        retryCallback.get().run();
        Mockito.verify(followUpQueueService, Mockito.times(2))
                .admitHead(Mockito.eq(sessionId), Mockito.any());
        Mockito.verify(taskScheduler, Mockito.times(1))
                .schedule(Mockito.any(Runnable.class), Mockito.any(java.time.Instant.class));
    }

    @Test
    void followUpQueueRoutesEnforceIdempotencyCapacityAndNormalChatGate() {
        String parentRunId = UUID.randomUUID().toString();
        chatRunRepository.saveAndFlush(new ChatRun(parentRunId, sessionId, userId, workspaceId,
                "follow-up-parent-" + UUID.randomUUID(), "a".repeat(64), "test-provider", "test-model",
                "none", "running"));
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", "follow-up-key-1");
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("content", "continue the active task");
        request.put("branchId", branchId);
        request.put("toolMode", "none");
        request.put("provider", "test-provider");
        request.put("model", "test-model");
        String queueUrl = baseUrl + "/api/v1/sessions/" + sessionId + "/follow-ups";
        ResponseEntity<Map> created = restClient.exchange(
                queueUrl, HttpMethod.POST, new HttpEntity<>(request, headers), Map.class);
        assertEquals(HttpStatus.ACCEPTED, created.getStatusCode());
        assertEquals(1, ((Number) created.getBody().get("outstandingCount")).intValue());
        ResponseEntity<Map> replay = restClient.exchange(
                queueUrl, HttpMethod.POST, new HttpEntity<>(request, headers), Map.class);
        assertEquals(HttpStatus.OK, replay.getStatusCode());
        assertEquals(1, ((Number) replay.getBody().get("outstandingCount")).intValue());
        Map<String, Object> changedModel = new LinkedHashMap<>(request);
        changedModel.put("content", "Different follow-up content");
        ResponseEntity<Map> reusedKey = restClient.exchange(
                queueUrl, HttpMethod.POST, new HttpEntity<>(changedModel, headers), Map.class);
        assertEquals(HttpStatus.CONFLICT, reusedKey.getStatusCode());
        assertEquals("IDEMPOTENCY_KEY_REUSED", reusedKey.getBody().get("code"));
        for (int sequence = 2; sequence <= 5; sequence++) {
            headers.set("Idempotency-Key", "follow-up-key-" + sequence);
            ResponseEntity<Map> queued = restClient.exchange(
                    queueUrl, HttpMethod.POST, new HttpEntity<>(request, headers), Map.class);
            assertEquals(HttpStatus.ACCEPTED, queued.getStatusCode());
        }
        headers.set("Idempotency-Key", "follow-up-over-capacity");
        ResponseEntity<Map> full = restClient.exchange(
                queueUrl, HttpMethod.POST, new HttpEntity<>(request, headers), Map.class);
        assertEquals(HttpStatus.CONFLICT, full.getStatusCode());
        assertEquals("FOLLOW_UP_QUEUE_FULL", full.getBody().get("code"));
        Map<String, Object> normalChat = Map.of(
                "sessionId", sessionId,
                "branchId", branchId,
                "content", "must wait until Follow-up queue drains");
        ResponseEntity<Map> blockedChat = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, chatEntity(normalChat, headers), Map.class);
        assertEquals(HttpStatus.CONFLICT, blockedChat.getStatusCode());
        assertEquals("FOLLOW_UP_QUEUE_NOT_EMPTY", blockedChat.getBody().get("code"));
        ResponseEntity<Map> snapshot = restClient.exchange(
                queueUrl, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, snapshot.getStatusCode());
        List<?> items = (List<?>) snapshot.getBody().get("items");
        String firstItemId = (String) ((Map<?, ?>) items.get(0)).get("queueItemId");
        ResponseEntity<Map> withdrawn = restClient.exchange(
                queueUrl + "/" + firstItemId, HttpMethod.DELETE, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, withdrawn.getStatusCode());
        assertEquals(4, ((Number) withdrawn.getBody().get("outstandingCount")).intValue());
        ResponseEntity<Map> unchanged = restClient.exchange(
                queueUrl + "/continue", HttpMethod.POST, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, unchanged.getStatusCode());
    }

    @Test
    void chat_withAttachments_persistsMessageAndUpdatesFiles() throws IOException {
        FileStorageService.ChatAttachment file = ChatAttachmentTestData.draft(
                fileStorageService, fileBindingService,
                UUID.fromString(userId), UUID.fromString(workspaceId),
                UUID.fromString(sessionId), "chat.txt", "text/plain",
                "attachment content".getBytes());
        String sseBody = "event: token\ndata: {\"content\":\"hello\"}\n\n"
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
                "content", "Message with attachment",
                "toParticipantIds", List.of(primaryParticipantId()),
                "workspaceId", workspaceId,
                "userId", userId,
                "origin", ChatRun.ORIGIN_SPAWN,
                "attachments", List.of(file.fileId())
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<Map<String, Object>> entity = chatEntity(request, headers);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, entity, Map.class);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        assertEquals("accepted", response.getBody().get("status"));
        assertEquals(ChatRun.ORIGIN_USER_SUBMISSION, response.getBody().get("origin"));
        List<Message> messages = pollMessages(5000);
        assertFalse(messages.isEmpty());
        Message userMsg = messages.stream().filter(m -> m.getRole() == MessageRole.USER).findFirst().orElseThrow();
        assertEquals("Message with attachment", userMsg.getContent());
        assertNotNull(userMsg.getAttachments());
        assertTrue(userMsg.getAttachments().contains(file.fileId().toString()));
        FileStorageService.ChatAttachment updated = fileBindingService
                .findChatAttachment(file.fileId()).orElseThrow();
        assertEquals(userMsg.getId(), updated.messageId());
        Message assistantMsg = messages.stream().filter(m -> m.getRole() == MessageRole.ASSISTANT).findFirst().orElse(null);
        assertNotNull(assistantMsg, "Assistant reply should be persisted");
        assertEquals("hello", assistantMsg.getContent());
        String attachedRunId = (String) response.getBody().get("runId");
        await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> {
            ChatRun settled = chatRunRepository.findById(UUID.fromString(attachedRunId)).orElseThrow();
            assertEquals("succeeded", settled.getStatus());
            assertEquals("success", settled.getTerminalOutcome());
        });
        ChatRun run = chatRunRepository.findById(UUID.fromString(attachedRunId)).orElseThrow();
        assertEquals("succeeded", run.getStatus());
        assertEquals("success", run.getTerminalOutcome());
        assertEquals(userMsg.getId().toString(), run.getUserMessageId());
        assertEquals(assistantMsg.getId().toString(), run.getAssistantMessageId());
        ResponseEntity<Map> recovered = restClient.exchange(
                baseUrl + "/api/v1/chat/runs/" + run.getId(), HttpMethod.GET,
                new HttpEntity<>(headers), Map.class);
        assertEquals(ChatRun.ORIGIN_USER_SUBMISSION, recovered.getBody().get("origin"));
        ResponseEntity<Map> runList = restClient.exchange(
                baseUrl + "/api/v1/chat/sessions/" + sessionId + "/runs",
                HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, runList.getStatusCode());
        assertEquals(sessionId, runList.getBody().get("sessionId"));
        List<Map<String, Object>> runItems = (List<Map<String, Object>>) runList.getBody().get("runs");
        assertEquals(1, runItems.size());
        assertEquals(run.getId().toString(), runItems.getFirst().get("runId"));
        assertEquals("succeeded", runItems.getFirst().get("status"));
        assertNull(response.getBody().get("operationId"));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_run_history WHERE run_id = CAST(? AS UUID)",
                Integer.class, run.getId().toString()), "the terminal must write exactly one chat_run_history row");
    }

    @Test
    void relayedTokenEvent_isStampedWithDispatchRunIdWhenTheAgentOmitsIt() {
        stubAgentSuccessReply();
        ResponseEntity<Map> response = postChat("hello");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = acceptedRunId(response);
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("token"),
                org.mockito.ArgumentMatchers.argThat(payload -> payload instanceof Map<?, ?> map
                        && runId.equals(String.valueOf(map.get("runId")))),
                any());
    }

    @Test
    void relayedTokenEvent_keepsAnExplicitAgentRunId() {
        String sseBody = "event: token\ndata: {\"content\":\"hello\",\"runId\":\"agent-stated-run\"}\n\n"
                + "event: done\ndata: {\"type\":\"done\",\"outcome\":\"success\"}\n\n";
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            byte[] responseBody = sseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, responseBody.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(responseBody);
            }
        });
        ResponseEntity<Map> response = postChat("hello");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("token"),
                org.mockito.ArgumentMatchers.argThat(payload -> payload instanceof Map<?, ?> map
                        && "agent-stated-run".equals(String.valueOf(map.get("runId")))),
                any());
    }

    @Test
    void participantAttributionDoesNotCrossUnderConcurrentRuns() throws Exception {
        String[] pair = seedMentionPair("AttributionMember");
        assertFalse(pair[0].equals(pair[1]), "the two runs must have different responders");
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        agentServer.createContext("/internal/v1/agent/chat", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE);
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("event: token\ndata: {\"content\":\"live\"}\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                release.await(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (IOException | InterruptedException gone) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            ResponseEntity<Map> first = postChat("attribution A");
            ResponseEntity<Map> second = postChatWithTo("attribution B", List.of(pair[1]));
            assertEquals(HttpStatus.ACCEPTED, first.getStatusCode());
            assertEquals(HttpStatus.ACCEPTED, second.getStatusCode());
            String runA = (String) first.getBody().get("runId"),
                runB = (String) second.getBody().get("runId");
            assertFalse(runA.equals(runB), "the two submissions must be two distinct runs");
            await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(2,
                    jdbcTemplate.queryForObject(
                            "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ? "
                                    + "AND status NOT IN ('succeeded','failed','cancelled','partial','ambiguous')",
                            Integer.class, sessionId)));
            dispatchRelayedToken(runA, "from-a");
            dispatchRelayedToken(runB, "from-b");
            dispatchRelayedToken(runA, "from-a-again");
            verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("token"),
                    org.mockito.ArgumentMatchers.argThat(payload -> payload instanceof Map<?, ?> map
                            && "from-a".equals(map.get("content"))
                            && runA.equals(String.valueOf(map.get("runId")))),
                    eq(pair[0]));
            verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("token"),
                    org.mockito.ArgumentMatchers.argThat(payload -> payload instanceof Map<?, ?> map
                            && "from-b".equals(map.get("content"))
                            && runB.equals(String.valueOf(map.get("runId")))),
                    eq(pair[1]));
            verify(sseEmitterManager, timeout(5000)).send(eq(sessionId), eq("token"),
                    org.mockito.ArgumentMatchers.argThat(payload -> payload instanceof Map<?, ?> map
                            && "from-a-again".equals(map.get("content"))
                            && runA.equals(String.valueOf(map.get("runId")))),
                    eq(pair[0]));
        } finally {
            release.countDown();
        }
    }
}
