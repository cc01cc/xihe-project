package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRunHistory;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatIntegrationTest extends ChatIntegrationTestBase {
    @Test
    void postChatWithoutAuthReturns401() {
        Map<String, Object> request = Map.of(
                "sessionId", "aaaaaaad-0000-0000-0000-000000000000",
                "content", "Hello"
        );
        ResponseEntity<Map> response = restClient.postForEntity(
                baseUrl + "/api/v1/chat", request, Map.class);
        assertEquals(HttpStatus.UNAUTHORIZED.value(), response.getStatusCode().value());
    }

    @Test
    void postChatWithoutSessionPrincipalPersistsMessageOnlyWithoutRun() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        sessionRepository.saveAndFlush(session);
        clearPrimary(sessionId);
        openSse(sessionId);
        ResponseEntity<Map> response = postChatWithoutTarget(sessionId, "message without an agent");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("message_only", response.getBody().get("status"));
        assertNull(response.getBody().get("runId"));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?", Integer.class, sessionId));
        assertEquals(1, messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size(),
                "the message is persisted even when no agent answers");
        assertFalse(mcpInvocationRepository.existsBySessionId(sessionId));
    }

    @Test
    void postChatWithExplicitPrincipalOnUnboundSessionIgnoresThePrincipalAndStoresTheMessage() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        Session session = sessionRepository.findById(UUID.fromString(sessionId)).orElseThrow();
        sessionRepository.saveAndFlush(session);
        clearPrimary(sessionId);
        openSse(sessionId);
        String selectedBranchId = branchPathService.ensureRootBranchId(sessionId);
        ResponseEntity<Map> response = postChatOnBranch(
                sessionId, "bind on first message", selectedBranchId, principalId, "first-bind-idem", false);
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        assertEquals("message_only", response.getBody().get("status"));
        assertFalse(sessionParticipantRepository.defaultToPrincipalId(UUID.fromString(sessionId)).isPresent(),
                "no PRIMARY may be created from an explicit request principal");
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?", Integer.class, sessionId));
        assertEquals(1, messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).size());
        assertFalse(mcpInvocationRepository.existsBySessionId(sessionId));
    }

    @Test
    void postChatForMissingSessionDoesNotLazyCreateSessionOrRun() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        sessionRepository.deleteById(UUID.fromString(sessionId));
        ResponseEntity<Map> response = postChat(sessionId, "must not recreate");
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertFalse(sessionRepository.existsById(UUID.fromString(sessionId)));
        assertFalse(chatRunRepository.existsBySessionId(sessionId));
    }

    @Test
    void postChatWithAuthReturnsAccepted() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "branchId", branchPathService.ensureRootBranchId(sessionId),
                "content", "Hello, this is a test message",
                "toParticipantIds", List.of(primaryParticipantId(sessionId)),
                "userId", userId,
                "workspaceId", workspaceId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(request, headers);
        ResponseEntity<Map> response = restClient.exchange(
                baseUrl + "/api/v1/chat", HttpMethod.POST, entity, Map.class);
        assertEquals(HttpStatus.ACCEPTED.value(), response.getStatusCode().value());
        Map<String, Object> body = response.getBody();
        assertNotNull(body);
        assertEquals("accepted", body.get("status"));
        assertEquals(sessionId, body.get("sessionId"));
        assertNotNull(body.get("messageId"));
        assertNotNull(body.get("runId"));
    }

    @Test
    void publicChatPersistsSelectedBranchOnRunAndUserMessage() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        String rootBranchId = branchPathService.ensureRootBranchId(sessionId);
        String historyRunId = UUID.randomUUID().toString();
        ChatRun historyRun = new ChatRun(historyRunId, sessionId, userId, workspaceId,
                "branch-history-" + historyRunId, "a".repeat(64), "provider", "model", "none", "succeeded");
        historyRun.setBranchId(rootBranchId);
        historyRun.setTerminalAt(java.time.Instant.now());
        historyRun.setTerminalOutcome("success");
        historyRun = chatRunRepository.saveAndFlush(historyRun);
        Message historyUser = new Message(sessionId, MessageRole.USER, "historical prompt");
        historyUser.setRunId(historyRunId);
        historyUser.setBranchId(rootBranchId);
        historyUser = messageRepository.saveAndFlush(historyUser);
        Message historyAssistant = new Message(sessionId, MessageRole.ASSISTANT, "historical answer");
        historyAssistant.setRunId(historyRunId);
        historyAssistant.setBranchId(rootBranchId);
        historyAssistant = messageRepository.saveAndFlush(historyAssistant);
        historyRun.setUserMessageId(historyUser.getId().toString());
        historyRun.setAssistantMessageId(historyAssistant.getId().toString());
        chatRunRepository.saveAndFlush(historyRun);
        eventStoreService.append(sessionId, workspaceId, userId, "prompt.admitted",
                Map.of("message", Map.of("role", "human", "content", "historical prompt")),
                historyRunId, rootBranchId);
        eventStoreService.append(sessionId, workspaceId, userId, "assistant.responded",
                Map.of("message", Map.of("role", "ai", "content", "historical answer")),
                historyRunId, rootBranchId);
        Message anchor = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).stream()
                .filter(message -> message.getRole() == MessageRole.ASSISTANT)
                .reduce((first, second) -> second)
                .orElseThrow();
        ResponseEntity<Map> createdBranch = postBranch(
                sessionId, "branch-chat-create", rootBranchId, anchor.getId().toString());
        assertEquals(HttpStatus.CREATED, createdBranch.getStatusCode(), String.valueOf(createdBranch.getBody()));
        String selectedBranchId = (String) createdBranch.getBody().get("branchId");
        openSse(sessionId);
        ResponseEntity<Map> response = postChatOnBranch(
                sessionId, "write on selected branch", selectedBranchId, principalId, "branch-chat-selected");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");
        ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
        assertEquals(selectedBranchId, run.getBranchId());
        Message userMessage = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).stream()
                .filter(message -> runId.equals(message.getRunId()))
                .filter(message -> message.getRole() == MessageRole.USER)
                .findFirst().orElseThrow();
        assertEquals(selectedBranchId, userMessage.getBranchId());
        awaitMessageCount(sessionId, 4);
        awaitDoneEvents(1);
    }

    @Test
    void terminalDoneSseIsEmittedOnlyAfterDurableTerminalCommit() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        ResponseEntity<Map> response = postChat(sessionId, "verify terminal SSE ordering");
        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        String runId = (String) response.getBody().get("runId");
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(
                () -> assertTrue(doneEvents.get() >= 1, "the Agent terminal event reaches the live SSE client"));
        assertEquals(0, terminalDoneBeforeCommit.get(),
                "the live SSE client must never observe done before terminal_at is durable");
        ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
        assertEquals("succeeded", run.getStatus());
        assertNotNull(run.getTerminalAt());
    }

    @Test
    void budgetExhaustedConvergesToFailedWithDurableDimension() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        BUDGET_EXHAUSTED.set(true);
        try {
            ResponseEntity<Map> response = postChat(sessionId, "loop until the budget stops me");
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
            String runId = (String) response.getBody().get("runId");
            awaitDoneEvents(1);
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("error", run.getTerminalOutcome());
            assertEquals("RUN_BUDGET_EXHAUSTED", run.getErrorCode());
            assertEquals("budgetDimension=turns", run.getErrorDetail());
            assertNotNull(run.getTerminalAt());
            List<ChatRunHistory> history = historyRepository
                    .findByRunIdOrderBySequenceAsc(UUID.fromString(runId));
            assertEquals(1, history.size());
            assertEquals("terminal", history.get(0).getEventType());
            assertEquals("failed", history.get(0).getToStatus());
            assertEquals("RUN_BUDGET_EXHAUSTED", history.get(0).getErrorCode());
            assertEquals("{\"budgetDimension\":\"turns\"}", history.get(0).getPayload());
        } finally {
            BUDGET_EXHAUSTED.set(false);
        }
        ResponseEntity<Map> second = postChat(sessionId, "resume after budget exhaustion");
        assertEquals(HttpStatus.ACCEPTED, second.getStatusCode());
        awaitDoneEvents(2);
        ChatRun resumed = chatRunRepository.findById(
                UUID.fromString((String) second.getBody().get("runId"))).orElseThrow();
        assertEquals("succeeded", resumed.getStatus());
    }

    @Test
    void noProgressConvergesToFailedAndAllowsResume() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        NO_PROGRESS.set(true);
        try {
            ResponseEntity<Map> response = postChat(sessionId, "repeat the same call until stopped");
            assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
            String runId = (String) response.getBody().get("runId");
            awaitDoneEvents(1);
            ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
            assertEquals("failed", run.getStatus());
            assertEquals("error", run.getTerminalOutcome());
            assertEquals("RUN_NO_PROGRESS", run.getErrorCode());
            assertNull(run.getErrorDetail());
            assertNotNull(run.getTerminalAt());
            List<ChatRunHistory> history = historyRepository
                    .findByRunIdOrderBySequenceAsc(UUID.fromString(runId));
            assertEquals(1, history.size());
            assertEquals("terminal", history.get(0).getEventType());
            assertEquals("failed", history.get(0).getToStatus());
            assertEquals("RUN_NO_PROGRESS", history.get(0).getErrorCode());
        } finally {
            NO_PROGRESS.set(false);
        }
        ResponseEntity<Map> second = postChat(sessionId, "resume after the loop guard stopped it");
        assertEquals(HttpStatus.ACCEPTED, second.getStatusCode());
        awaitDoneEvents(2);
        ChatRun resumed = chatRunRepository.findById(
                UUID.fromString((String) second.getBody().get("runId"))).orElseThrow();
        assertEquals("succeeded", resumed.getStatus());
    }

    @Test
    void messageIsPersistedToDatabase() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        Map<String, Object> request = Map.of(
                "sessionId", sessionId,
                "branchId", branchPathService.ensureRootBranchId(sessionId),
                "content", "This message must be persisted",
                "toParticipantIds", List.of(primaryParticipantId(sessionId)),
                "userId", userId,
                "workspaceId", workspaceId
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(authToken);
        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(request, headers);
        restClient.exchange(baseUrl + "/api/v1/chat", HttpMethod.POST, entity, Map.class);
        awaitMessageCount(sessionId, 2);
        List<Message> messages = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
        assertFalse(messages.isEmpty());
        Message msg = messages.stream()
                .filter(message -> message.getRole() == MessageRole.USER)
                .findFirst()
                .orElseThrow();
        assertEquals("This message must be persisted", msg.getContent());
        assertEquals(MessageRole.USER, msg.getRole());
        assertEquals(sessionId, msg.getSessionId());
        assertNotNull(msg.getId());
        assertNotNull(msg.getCreatedAt());
    }

    @Test
    void postChatTwiceAfterDoneKeepsSessionSse() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        ResponseEntity<Map> first = postChat(sessionId, "first message");
        assertEquals(HttpStatus.ACCEPTED, first.getStatusCode());
        awaitMessageCount(sessionId, 2);
        awaitDoneEvents(1);
        ResponseEntity<Map> second = postChat(sessionId, "second message");
        assertEquals(HttpStatus.ACCEPTED, second.getStatusCode());
        awaitMessageCount(sessionId, 4);
        awaitDoneEvents(2);
        List<Message> messages = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
        assertEquals(2, messages.stream().filter(message -> message.getRole() == MessageRole.USER).count());
        assertEquals(2, messages.stream().filter(message -> message.getRole() == MessageRole.ASSISTANT).count());
        synchronized (sseTranscript) {
            assertTrue(countSseEvents("token") >= 2);
            assertTrue(countSseEvents("done") >= 2);
        }
    }

    @Test
    void concurrentPostChatAdmitsTwoRunsUnderTheDefaultCap() throws Exception {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        HOLD_CHAT_STREAM.set(true);
        cancelSignal = new java.util.concurrent.CountDownLatch(1);
        try {
            List<ResponseEntity<Map>> responses = postChatConcurrently(sessionId,
                    List.of("concurrent content A", "concurrent content B"),
                    List.of("conc-cap2-a", "conc-cap2-b"));
            assertEquals(2, countByStatus(responses, HttpStatus.ACCEPTED),
                    "both submissions must be admitted under cap=2: " + describeStatuses(responses));
            assertEquals(0, countByStatus(responses, HttpStatus.CONFLICT),
                    "no submission may conflict while a slot is free: " + describeStatuses(responses));
            assertEquals(2, countRunRows(sessionId));
            assertEquals(2, messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).stream()
                    .filter(message -> message.getRole() == MessageRole.USER).count());
            assertEquals(2, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ? "
                            + "AND status IN ('accepted','queued','running','streaming',"
                            + "'awaiting_approval','dispatching','cancelling')",
                    Integer.class, sessionId),
                    "both runs stay in flight while the fake agent holds the streams");
        } finally {
            HOLD_CHAT_STREAM.set(false);
            cancelSignal.countDown();
        }
    }

    @Test
    void concurrentPostChatUnderCapOneAdmitsExactlyOneRun() throws Exception {
        configService.putLayer("instance", "agent-config",
                Map.of("maxConcurrentRunsPerSession", "1"), "test", null, null);
        String sessionId = UUID.randomUUID().toString();
        try {
            createSession(sessionId);
            openSse(sessionId);
            HOLD_CHAT_STREAM.set(true);
            cancelSignal = new java.util.concurrent.CountDownLatch(1);
            try {
                List<ResponseEntity<Map>> responses = postChatConcurrently(sessionId,
                        List.of("concurrent content A", "concurrent content B"),
                        List.of("conc-diff-key-a", "conc-diff-key-b"));
                assertEquals(1, countByStatus(responses, HttpStatus.ACCEPTED),
                        "exactly one submission must be admitted: " + describeStatuses(responses));
                assertEquals(1, countByStatus(responses, HttpStatus.CONFLICT),
                        "exactly one submission must conflict: " + describeStatuses(responses));
                ResponseEntity<Map> conflict = responses.stream()
                        .filter(response -> response.getStatusCode() == HttpStatus.CONFLICT)
                        .findFirst()
                        .orElseThrow();
                assertEquals("CHAT_IN_PROGRESS", conflict.getBody().get("code"));
                assertEquals(1, countNonTerminalRunRows(sessionId),
                        "exactly one run may stay in flight under cap=1: " + runStatusSummary(sessionId));
                assertEquals(1, countFailedTraceRunRows(sessionId),
                        "the refused send must leave exactly one CHAT_IN_PROGRESS trace run: "
                                + runStatusSummary(sessionId));
                assertEquals(2, messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).stream()
                        .filter(message -> message.getRole() == MessageRole.USER).count(),
                        "one live turn + one durable trace for the refused send");
            } finally {
                HOLD_CHAT_STREAM.set(false);
                cancelSignal.countDown();
            }
        } finally {
            configService.deleteKey("instance", "agent-config",
                    "maxConcurrentRunsPerSession", "test", null, null);
        }
    }

    @Test
    void concurrentPostChatWithSameKeyNeverProducesServerError() throws Exception {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        HOLD_CHAT_STREAM.set(true);
        cancelSignal = new java.util.concurrent.CountDownLatch(1);
        try {
            List<ResponseEntity<Map>> responses = postChatConcurrently(sessionId,
                    List.of("same concurrent content", "same concurrent content"),
                    List.of("conc-same-key", "conc-same-key"));
            for (ResponseEntity<Map> response : responses) {
                assertTrue(response.getStatusCode() == HttpStatus.ACCEPTED
                                || response.getStatusCode() == HttpStatus.CONFLICT,
                        "only 202/409 are allowed, got " + response.getStatusCode()
                                + ": " + describeStatuses(responses));
            }
            assertEquals(1, countRunRows(sessionId));
            List<String> acceptedRunIds = responses.stream()
                    .filter(response -> response.getStatusCode() == HttpStatus.ACCEPTED)
                    .map(response -> (String) response.getBody().get("runId"))
                    .toList();
            if (acceptedRunIds.size() == 2) {
                assertEquals(acceptedRunIds.get(0), acceptedRunIds.get(1),
                        "an idempotent replay must return the original runId");
            }
        } finally {
            HOLD_CHAT_STREAM.set(false);
            cancelSignal.countDown();
        }
    }

    @Test
    void deleteSessionWithoutInFlightRunClosesSse() {
        String sessionId = UUID.randomUUID().toString();
        createSession(sessionId);
        openSse(sessionId);
        assertTrue(awaitSseEventCount("connected", 1, 3000), "SSE must be connected first");
        ResponseEntity<Void> response = deleteSession(sessionId);
        assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
        assertTrue(awaitSseClosed(3000), "server must complete the session SSE after delete");
        assertFalse(sseEmitterManager.hasEmitter(sessionId), "emitter must be unregistered");
        synchronized (sseTranscript) {
            assertEquals(0, countSseEvents("error"), "active delete must not emit error events");
        }
        assertTrue(sessionRepository.findById(UUID.fromString(sessionId)).isEmpty());
    }

    @Test
    void deleteSessionWithInFlightRunDeliversCancelledTerminalThenClosesSse() {
        HOLD_CHAT_STREAM.set(true);
        cancelSignal = new java.util.concurrent.CountDownLatch(1);
        try {
            String sessionId = UUID.randomUUID().toString();
            createSession(sessionId);
            openSse(sessionId);
            ResponseEntity<Map> chat = postChat(sessionId, "hold this run");
            assertEquals(HttpStatus.ACCEPTED, chat.getStatusCode());
            assertTrue(awaitSseEventCount("token", 1, 5000), "relay must be in-flight before delete");
            ResponseEntity<Void> response = deleteSession(sessionId);
            assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
            assertTrue(awaitSseEventCount("error", 1, 5000),
                    "cancelled terminal error must reach the session SSE before close");
            assertTrue(awaitSseEventCount("done", 1, 5000),
                    "terminal done must reach the session SSE before close");
            assertTrue(awaitSseClosed(5000), "connection must end after terminal delivery");
            assertFalse(sseEmitterManager.hasEmitter(sessionId), "emitter must be unregistered");
            synchronized (sseTranscript) {
                String transcript = sseTranscript.toString();
                assertTrue(transcript.contains("\"code\":\"cancelled\""), transcript);
                assertTrue(transcript.indexOf("event:error") < transcript.indexOf("event:done"),
                        "terminal sequence must be error before done: " + transcript);
            }
            assertTrue(sessionRepository.findById(UUID.fromString(sessionId)).isEmpty());
        } finally {
            HOLD_CHAT_STREAM.set(false);
            cancelSignal.countDown();
        }
    }
}
