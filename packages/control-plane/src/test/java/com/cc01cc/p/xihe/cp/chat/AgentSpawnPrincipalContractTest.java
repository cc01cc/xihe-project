package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;

class AgentSpawnPrincipalContractTest extends AgentSpawnPrincipalContractTestBase {
    @Test
    void spawnRouteDerivesIdentityFromDurableParentAndCreatesChildInOneTransaction() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"build the widget\"}");
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();
        int grantsBefore = grantCount();
        doAnswer(invocation -> {
            String dispatchedRunId = invocation.getArgument(0);
            ChatRun committedChild = chatRunRepository.findById(UUID.fromString(dispatchedRunId)).orElseThrow();
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM chat_runs WHERE CAST(id AS VARCHAR) = ? "
                            + "AND waiting_on_run_id IS NOT NULL AND waiting_tool_call_id IS NOT NULL",
                    Integer.class, dispatchedRunId), "dispatch must observe the committed parent waiting link");
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM audit_logs WHERE action = 'agent_spawn_created' AND resource_id = ?",
                    Integer.class, committedChild.getSessionId()), "dispatch must observe the committed audit row");
            return ChatController.DispatchOutcome.ok();
        }).when(chatController).dispatchSpawnRunDetailed(anyString());
        ResponseEntity<Map> response = spawnWithLease(parent, parent.toolCallId());
        assertEquals(HttpStatus.OK, response.getStatusCode());
        Map<String, Object> body = response.getBody();
        assertNotNull(body);
        assertEquals(workspaceId, body.get("workspaceId"));
        assertEquals(principalId.toString(), body.get("principalId"));
        Session child = sessionRepository
                .findById(UUID.fromString((String) body.get("sessionId"))).orElseThrow();
        assertEquals(Session.KIND_SPAWN, child.getKind());
        assertEquals(parent.parentSessionId(), child.getSpawnedFromSessionId().toString());
        assertEquals(parent.parentRunId(), child.getSpawnedFromRunId().toString());
        assertNotNull(child.getSpawnedAt());
        assertEquals(principalId,
                sessionParticipantRepository.defaultToPrincipalId(child.getId()).orElse(null),
                "PLAN-0689 A7: the spawn child's identity is its PRIMARY participant");
        Session parentSession = sessionRepository
                .findById(UUID.fromString(parent.parentSessionId())).orElseThrow();
        assertEquals(parentSession.getTitle(), child.getTitle());
        ChatRun spawnRun = chatRunRepository
                .findById(UUID.fromString((String) body.get("runId"))).orElseThrow();
        fixtureRunIds.add(spawnRun.getId().toString());
        assertEquals(ChatRun.ORIGIN_SPAWN, spawnRun.getOrigin());
        assertEquals(child.getId().toString(), spawnRun.getSessionId());
        assertEquals(workspaceId, spawnRun.getWorkspaceId());
        assertEquals(parent.toolCallId(), spawnRun.getIdempotencyKey());
        assertEquals(parent.parentRunId(), spawnRun.getWaitingOnRunId());
        assertEquals(parent.toolCallId(), spawnRun.getWaitingToolCallId());
        List<Message> childMessages = messageRepository
                .findBySessionIdOrderByCreatedAtAsc(child.getId().toString());
        assertEquals(1, childMessages.size());
        assertEquals("build the widget", childMessages.get(0).getContent());
        ChatRun parentRun = chatRunRepository.findById(UUID.fromString(parent.parentRunId())).orElseThrow();
        assertEquals(RunWakeupService.AWAITING_CHILD_STATUS, parentRun.getStatus());
        assertEquals(spawnRun.getId().toString(), parentRun.getAwaitingChildRunId());
        assertEquals(parent.toolCallId(), parentRun.getAwaitingChildToolCallId());
        assertNull(parentRun.getWaitingOnRunId(), "the child run owns the waiting link");
        assertEquals(sessionsBefore + 1, sessionCount());
        assertEquals(runsBefore + 1, runCount());
        assertEquals(grantsBefore, grantCount());
        verify(chatController).dispatchSpawnRunDetailed(spawnRun.getId().toString());
    }

    @Test
    void spawnRouteRejectsBadBearerAndUnknownReferencesWithoutWrites() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"unknown reference test\"}");
        assertNoWrites(() -> {
            ResponseEntity<Map> wrongToken = spawnRequest(parent.parentRunId(), parent.toolCallId(), "wrong-token");
            assertEquals(HttpStatus.UNAUTHORIZED, wrongToken.getStatusCode());
            ResponseEntity<Map> noBearer = spawnRequest(parent.parentRunId(), parent.toolCallId(), null);
            assertEquals(HttpStatus.UNAUTHORIZED, noBearer.getStatusCode());
        });
        assertNoWrites(() -> {
            ResponseEntity<Map> unknownParent = postSpawnWithLease(
                    Map.of("parentRunId", UUID.randomUUID().toString(), "toolCallId", parent.toolCallId()),
                    parent.lease(), null);
            assertEquals(HttpStatus.NOT_FOUND, unknownParent.getStatusCode());
            assertEquals("SPAWN_PARENT_RUN_NOT_FOUND", unknownParent.getBody().get("code"));
        });
        assertNoWrites(() -> {
            ResponseEntity<Map> unknownItem = postSpawnWithLease(
                    Map.of("parentRunId", parent.parentRunId(), "toolCallId", UUID.randomUUID().toString()),
                    parent.lease(), null);
            assertEquals(HttpStatus.NOT_FOUND, unknownItem.getStatusCode());
            assertEquals("SPAWN_EVENT_NOT_FOUND", unknownItem.getBody().get("code"));
        });
    }

    @Test
    void spawnRequiresExplicitGrantBeforeCreatingApprovalOrChild() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"requires explicit grant\"}");
        grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                "agent_principal", principalId));
        assertNoWrites(() -> {
            ResponseEntity<Map> response = spawnWithLease(parent, parent.toolCallId());
            assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
            assertEquals("FORBIDDEN", response.getBody().get("code"));
        });
        assertEquals(0, approvalCount(parent.parentSessionId()),
                "grant denial happens before durable approval creation");
    }

    @Test
    void spawnAcceptsLegacyEnvelopePreviewReachingTheGrantGate() {
        String envelope = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"spawn_agent\",\"arguments\":{\"prompt\":\"envelope child\"}}}";
        ParentFixture parent = fixture("spawn_agent", envelope);
        grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                "agent_principal", principalId));
        assertNoWrites(() -> {
            ResponseEntity<Map> response = spawnWithLease(parent, parent.toolCallId());
            assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
            assertEquals("FORBIDDEN", response.getBody().get("code"));
        });
        assertEquals(0, approvalCount(parent.parentSessionId()),
                "envelope preview must reach the grant gate, not die as SPAWN_ARGUMENTS_INVALID");
    }

    @Test
    void spawnManualApprovalConsumesMatchingGrantWithChildAndWaitingLink() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"approve this child\"}");
        Session parentSession = sessionRepository.findById(UUID.fromString(parent.parentSessionId())).orElseThrow();
        parentSession.setApprovalMode("manual");
        sessionRepository.saveAndFlush(parentSession);
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();
        ResponseEntity<Map> pending = spawnWithLease(parent, parent.toolCallId());
        assertEquals(HttpStatus.CONFLICT, pending.getStatusCode());
        assertEquals("APPROVAL_REQUIRED", pending.getBody().get("code"));
        assertEquals(AgentSpawnAuthorizationService.APPROVAL_GRANT_HEADER, pending.getBody().get("retryHeader"));
        String approvalId = (String) pending.getBody().get("approvalRequestId");
        assertNotNull(approvalId);
        assertEquals("awaiting_approval", chatRunRepository.findById(UUID.fromString(parent.parentRunId()))
                .orElseThrow().getStatus());
        assertEquals(sessionsBefore, sessionCount());
        assertEquals(runsBefore, runCount());
        approvalService.decide(approvalId, userId, workspaceId, ApprovalDecision.once());
        assertEquals("running", chatRunRepository.findById(UUID.fromString(parent.parentRunId()))
                .orElseThrow().getStatus());
        ResponseEntity<Map> approved = postSpawnWithLease(
                Map.of("parentRunId", parent.parentRunId(), "toolCallId", parent.toolCallId()),
                parent.lease(), approvalId);
        assertEquals(HttpStatus.OK, approved.getStatusCode());
        String childRunId = (String) approved.getBody().get("runId");
        String childSessionId = (String) approved.getBody().get("sessionId");
        assertEquals(sessionsBefore + 1, sessionCount());
        assertEquals(runsBefore + 1, runCount());
        ChatRun approvedChild = chatRunRepository.findById(UUID.fromString(childRunId)).orElseThrow();
        assertEquals(parent.parentRunId(), approvedChild.getWaitingOnRunId());
        assertEquals(parent.toolCallId(), approvedChild.getWaitingToolCallId());
        assertNotNull(chatApprovalRepository.findById(UUID.fromString(approvalId)).orElseThrow()
                .getGrantConsumedAt(), "the one-shot grant is consumed by the child transaction");
        ResponseEntity<Map> replay = postSpawnWithLease(
                Map.of("parentRunId", parent.parentRunId(), "toolCallId", parent.toolCallId()),
                parent.lease(), approvalId);
        assertEquals(HttpStatus.OK, replay.getStatusCode(), String.valueOf(replay.getBody()));
        assertEquals(childRunId, replay.getBody().get("runId"));
        assertEquals(childSessionId, replay.getBody().get("sessionId"));
        assertEquals(sessionsBefore + 1, sessionCount(), "approval replay must not create another child");
        assertEquals(runsBefore + 1, runCount(), "approval replay must not create another Run");
    }

    @Test
    void spawnRejectsTruncatedPreviewBeforeAuthorization() {
        ParentFixture parent = fixture("spawn_agent",
                "{\"prompt\":\"" + "x".repeat(5000) + "\"}");
        assertNoWrites(() -> {
            ResponseEntity<Map> response = spawnWithLease(parent, parent.toolCallId());
            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
            assertEquals("SPAWN_ARGUMENTS_INVALID", response.getBody().get("code"));
        });
        assertEquals(0, approvalCount(parent.parentSessionId()));
    }

    @Test
    void mcpSpawnInvocationMatchesDurableToolCallAndCarriesInvocationId() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"mcp child task\"}");
        HttpHeaders headers = spawnContextHeaders(parent);
        String mismatchedBody = mcpSpawnBody("different task");
        assertNoWrites(() -> {
            CpApiException mismatch = assertThrows(CpApiException.class,
                    () -> executionService.prepareMcpInvocation(mismatchedBody, headers,
                            parent.parentSessionId(), userId, workspaceId));
            assertEquals("SPAWN_ARGUMENTS_CHANGED", mismatch.getCode());
        });
        ChatSubmissionService.SpawnInvocation invocation = executionService.prepareMcpInvocation(
                mcpSpawnBody("mcp child task"), headers, parent.parentSessionId(), userId, workspaceId);
        assertEquals(parent.parentRunId(), invocation.parentRunId());
        assertEquals(parent.toolCallId(), invocation.toolCallId());
        assertNotNull(invocation.mcpInvocationId());
        assertNotEquals(invocation.mcpInvocationId().toString(), invocation.toolCallId());
        ChatSubmissionService.SpawnResult child = executionService.execute(invocation,
                new ChatSubmissionService.SpawnAuthorization(invocation.authorizationBody(), null, null));
        ChatRun waitingChild = chatRunRepository.findById(UUID.fromString(child.runId())).orElseThrow();
        assertEquals(parent.parentRunId(), waitingChild.getWaitingOnRunId());
        assertEquals(parent.toolCallId(), waitingChild.getWaitingToolCallId());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'agent_spawn_created' AND resource_id = ?",
                Integer.class, child.sessionId()));
    }

    @Test
    void spawnRouteRejectsNonSpawnAndCrossParentItemsWithoutWrites() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"non spawn test\"}");
        String sameParentNonSpawnCallId = appendToolCall(parent, "read_file", "agent");
        assertNoWrites(() -> {
            ResponseEntity<Map> nonSpawn = spawnWithLease(parent, sameParentNonSpawnCallId);
            assertEquals(HttpStatus.FORBIDDEN, nonSpawn.getStatusCode());
            assertEquals("FORBIDDEN", nonSpawn.getBody().get("code"));
        });
        ParentFixture secondParent = fixture("spawn_agent", "{\"prompt\":\"cross parent test\"}");
        String crossParentCallId = secondParent.toolCallId();
        assertNoWrites(() -> {
            ResponseEntity<Map> crossParent = spawnWithLease(parent, crossParentCallId);
            assertEquals(HttpStatus.FORBIDDEN, crossParent.getStatusCode());
            assertEquals("FORBIDDEN", crossParent.getBody().get("code"));
        });
        ParentFixture userSourced = fixture("spawn_agent", "{}", "ui");
        String userSourcedCallId = userSourced.toolCallId();
        assertNoWrites(() -> {
            ResponseEntity<Map> wrongSource = spawnWithLease(userSourced, userSourcedCallId);
            assertEquals(HttpStatus.NOT_FOUND, wrongSource.getStatusCode());
            assertEquals("SPAWN_EVENT_NOT_FOUND", wrongSource.getBody().get("code"));
        });
    }

    @Test
    void spawnRouteRejectsInjectedIdentityFieldsWithoutWrites() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"identity injection test\"}");
        assertNoWrites(() -> {
            Map<String, Object> injected = Map.of(
                    "parentRunId", parent.parentRunId(),
                    "toolCallId", parent.toolCallId(),
                    "principalId", UUID.randomUUID().toString(),
                    "userId", UUID.randomUUID().toString(),
                    "workspaceId", UUID.randomUUID().toString(),
                    "sessionId", UUID.randomUUID().toString(),
                    "grants", List.of(Map.of("actionClass", "action:read"))
            );
            ResponseEntity<Map> response = postSpawnWithLease(injected, parent.lease(), null);
            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
            assertEquals("INVALID_REQUEST", response.getBody().get("code"));
        });
        assertNoWrites(() -> {
            ResponseEntity<Map> malformed = postSpawnWithLease(
                    Map.of("parentRunId", "not-a-uuid", "toolCallId", parent.toolCallId()),
                    parent.lease(), null);
            assertEquals(HttpStatus.BAD_REQUEST, malformed.getStatusCode());
            assertEquals("INVALID_REQUEST", malformed.getBody().get("code"));
        });
        assertNoWrites(() -> {
            ResponseEntity<Map> missing = postSpawnWithLease(
                    Map.of("parentRunId", parent.parentRunId()), parent.lease(), null);
            assertEquals(HttpStatus.BAD_REQUEST, missing.getStatusCode());
            assertEquals("INVALID_REQUEST", missing.getBody().get("code"));
        });
    }

    @Test
    void spawnRouteReplaysIdempotentlyAndRejectsHashConflict() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"same spawn\"}");
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();
        ResponseEntity<Map> first = spawnWithLease(parent, parent.toolCallId());
        assertEquals(HttpStatus.OK, first.getStatusCode());
        ResponseEntity<Map> second = spawnWithLease(parent, parent.toolCallId());
        assertEquals(HttpStatus.OK, second.getStatusCode());
        assertEquals(first.getBody().get("sessionId"), second.getBody().get("sessionId"));
        assertEquals(first.getBody().get("runId"), second.getBody().get("runId"));
        assertEquals(sessionsBefore + 1, sessionCount());
        assertEquals(runsBefore + 1, runCount());
        jdbcTemplate.update("UPDATE chat_runs SET request_hash = ? WHERE CAST(id AS VARCHAR) = ?",
                "f".repeat(64), (String) first.getBody().get("runId"));
        ResponseEntity<Map> conflicting = spawnWithLease(parent, parent.toolCallId());
        assertEquals(HttpStatus.CONFLICT, conflicting.getStatusCode());
        assertEquals("IDEMPOTENCY_KEY_CONFLICT", conflicting.getBody().get("code"));
        assertEquals(sessionsBefore + 1, sessionCount());
        assertEquals(runsBefore + 1, runCount());
    }

    @Test
    void explicitTargetThatOptsOutRefusesBeforeApprovalAndChildWrites() {
        ParentFixture parent = fixture("spawn_agent",
                "{\"prompt\":\"delegate to target\",\"agentPrincipalId\":\"TARGET_ID\"}");
        AgentPrincipal target = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        target.setName("Opted-out target " + UUID.randomUUID().toString().substring(0, 8));
        target.setCreatedByUserId(userId);
        target.setAgentOwnerUserId(UUID.fromString(userId));
        target.setAcceptsDelegation(false);
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        target.setTemplateSnapshot(snapshot);
        target = agentPrincipalRepository.saveAndFlush(target);
        restrictedPrincipalIds.add(target.getId());
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(target.getId().toString(), workspaceId,
                expectedSessionCapNode()));
        String toolCallId = spawnInvocationWithTarget(parent, target.getId().toString());
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();
        int approvalsBefore = approvalCount(parent.parentSessionId());
        int refusedBefore = refusedAuditCount(toolCallId);
        ResponseEntity<Map> response = spawnWithLease(parent, toolCallId);
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode(), String.valueOf(response.getBody()));
        assertEquals("TARGET_REFUSED", response.getBody().get("code"));
        assertEquals(sessionsBefore, sessionCount(), "a target refusal must create no child Session");
        assertEquals(runsBefore, runCount(), "a target refusal must create no child Run");
        assertEquals(approvalsBefore, approvalCount(parent.parentSessionId()),
                "a target refusal must create no approval row");
        assertEquals(refusedBefore + 1, refusedAuditCount(toolCallId),
                "exactly one durable agent_spawn_refused row survives the transaction");
        String detail = jdbcTemplate.queryForObject(
                "SELECT details FROM audit_logs WHERE action = 'agent_spawn_refused' "
                        + "ORDER BY created_at DESC LIMIT 1", String.class);
        assertNotNull(detail);
        assertTrue(detail.contains("\"reason\":\"target_refused\""), detail);
        assertTrue(detail.contains("\"errorCode\":\"TARGET_REFUSED\""), detail);
        assertTrue(detail.contains("\"targetPrincipalId\":\"" + target.getId() + "\""), detail);
    }

    @Test
    void defaultTargetConsentStillCreatesTheChild() {
        ParentFixture parent = fixture("spawn_agent",
                "{\"prompt\":\"delegate to default target\",\"agentPrincipalId\":\"TARGET_ID\"}");
        AgentPrincipal target = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        target.setName("Default target " + UUID.randomUUID().toString().substring(0, 8));
        target.setCreatedByUserId(userId);
        target.setAgentOwnerUserId(UUID.fromString(userId));
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        target.setTemplateSnapshot(snapshot);
        target = agentPrincipalRepository.saveAndFlush(target);
        restrictedPrincipalIds.add(target.getId());
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(target.getId().toString(), workspaceId,
                expectedSessionCapNode()));
        String toolCallId = spawnInvocationWithTarget(parent, target.getId().toString());
        ResponseEntity<Map> response = spawnWithLease(parent, toolCallId);
        assertEquals(HttpStatus.OK, response.getStatusCode(), String.valueOf(response.getBody()));
        assertNotNull(response.getBody().get("sessionId"));
        assertEquals(target.getId().toString(), response.getBody().get("principalId"));
    }

    @Test
    void spawnRouteRejectsParentWithoutPrincipalOrWorkspaceBindingWithoutWrites() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"unbound parent test\"}");
        UUID parentSessionId = UUID.fromString(parent.parentSessionId());
        SessionParticipant primary = sessionParticipantRepository
                .findBySessionIdOrderByOrderIndexAsc(parentSessionId).stream()
                .filter(SessionParticipant::hasDefaultTo)
                .findFirst().orElseThrow();
        jdbcTemplate.update("DELETE FROM session_participant_cursors WHERE participant_id = ?", primary.getId());
        sessionParticipantRepository.delete(primary);
        sessionParticipantRepository.flush();
        assertNoWrites(() -> {
            ResponseEntity<Map> response = spawnWithLease(parent, parent.toolCallId());
            assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
            assertEquals("FORBIDDEN", response.getBody().get("code"));
        });
        bindPrimaryParticipant(parent.parentSessionId(), principalId.toString());
        workspaceAgentRepository.deleteById(new WorkspaceAgentId(principalId, UUID.fromString(workspaceId)));
        assertNoWrites(() -> {
            ResponseEntity<Map> response = spawnWithLease(parent, parent.toolCallId());
            assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
            assertEquals("FORBIDDEN", response.getBody().get("code"));
        });
    }

    @Test
    void concurrentSpawnRequestsCreateExactlyOneChild() throws Exception {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"concurrent spawn\"}");
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<ResponseEntity<Map>> firstFuture = executor.submit(() -> {
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("concurrent spawn test did not release start barrier");
            }
            return spawnWithLease(parent, parent.toolCallId());
        });
        Future<ResponseEntity<Map>> secondFuture = executor.submit(() -> {
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("concurrent spawn test did not release start barrier");
            }
            return spawnWithLease(parent, parent.toolCallId());
        });
        assertTrue(ready.await(5, TimeUnit.SECONDS), "both spawn requests must reach the start barrier");
        start.countDown();
        ResponseEntity<Map> first;
        ResponseEntity<Map> second;
        try {
            first = firstFuture.get(20, TimeUnit.SECONDS);
            second = secondFuture.get(20, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        assertEquals(HttpStatus.OK, first.getStatusCode());
        assertEquals(HttpStatus.OK, second.getStatusCode());
        assertEquals(first.getBody().get("sessionId"), second.getBody().get("sessionId"));
        assertEquals(first.getBody().get("runId"), second.getBody().get("runId"));
        assertEquals(sessionsBefore + 1, sessionCount());
        assertEquals(runsBefore + 1, runCount());
    }

    @Test
    void internalMcpToolCallAuthorizesOnlyTheLiveRunSessionInvocationAndToolName() throws Exception {
        ParentFixture authorized = fixture("read_file", "{\"path\":\"authorized.md\"}");
        ParentFixture restricted = restrictedFixture("read_file", "{\"path\":\"restricted.md\"}");
        WireMockServer runtime = new WireMockServer(options().dynamicPort());
        runtime.start();
        String originalRuntimeUrl = (String) ReflectionTestUtils.getField(mcpProxyController, "runtimeBaseUrl");
        Object timeoutService = ReflectionTestUtils.getField(mcpProxyController, "toolTimeoutService");
        @SuppressWarnings("unchecked")
        Map<String, Map<String, String>> toolCache =
                (Map<String, Map<String, String>>) ReflectionTestUtils.getField(timeoutService, "toolServerCache");
        @SuppressWarnings("unchecked")
        Map<String, Instant> cacheTimestamps =
                (Map<String, Instant>) ReflectionTestUtils.getField(timeoutService, "cacheTimestamps");
        Map<String, String> oldWorkspaceCache = toolCache.put(workspaceId,
                new ConcurrentHashMap<>(Map.of("read_file", "__system__", "list_directory", "__system__")));
        Instant oldCacheTimestamp = cacheTimestamps.put(workspaceId, Instant.now());
        String runtimePath = "/internal/v1/runtime/workspaces/" + workspaceId + "/mcp";
        runtime.stubFor(post(urlPathEqualTo(runtimePath))
                .withRequestBody(containing("\"method\":\"tools/call\""))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody("{\"jsonrpc\":\"2.0\",\"id\":14,\"result\":{\"content\":["
                                + "{\"type\":\"text\",\"text\":\"read-ok\"}],\"isError\":false}}")));
        ReflectionTestUtils.setField(mcpProxyController, "runtimeBaseUrl", runtime.baseUrl());
        try {
            int approvalsBefore = approvalCount(authorized.parentSessionId());
            ResponseEntity<String> allowed = mcpToolCall(
                    authorized.parentSessionId(), authorized.parentRunId(),
                    authorized.toolCallId(), "read_file");
            assertEquals(HttpStatus.OK, allowed.getStatusCode(), allowed.getBody());
            runtime.verify(1, postRequestedFor(urlPathEqualTo(runtimePath))
                    .withRequestBody(containing("\"name\":\"read_file\"")));
            int attemptsAfterAllow = invocationAttemptCount(authorized.invocationId());
            assertEquals(approvalsBefore, approvalCount(authorized.parentSessionId()));
            int restrictedAttemptsBefore = invocationAttemptCount(restricted.invocationId());
            ResponseEntity<String> crossSession = mcpToolCallWithBearer(
                    authorized.parentSessionId(), restricted.parentRunId(), restricted.toolCallId(),
                    "read_file", parentLeaseFor(restricted.parentRunId(), restricted.parentSessionId()));
            assertEquals(HttpStatus.FORBIDDEN, crossSession.getStatusCode(), crossSession.getBody());
            assertEquals("RUN_LEASE_SCOPE_DENIED",
                    objectMapper.readTree(crossSession.getBody()).path("code").asText());
            assertEquals(restrictedAttemptsBefore, invocationAttemptCount(restricted.invocationId()));
            ResponseEntity<String> noRun = mcpToolCallWithBearer(authorized.parentSessionId(),
                    UUID.randomUUID().toString(), authorized.toolCallId(), "read_file", "no-such-run-lease");
            assertEquals(HttpStatus.UNAUTHORIZED, noRun.getStatusCode(), noRun.getBody());
            assertMcpCallRejectedWithCodedEnvelopeWithoutRuntime(authorized.parentSessionId(), authorized.parentRunId(),
                    authorized.toolCallId(), "list_directory", runtimePath, runtime);
            assertMcpCallRejectedWithCodedEnvelopeWithoutRuntime(authorized.parentSessionId(), authorized.parentRunId(),
                    null, "read_file", runtimePath, runtime);
            ParentFixture otherWorkspace = fixtureInOtherWorkspace();
            int crossWorkspaceAttemptsBefore = invocationAttemptCount(otherWorkspace.invocationId());
            ResponseEntity<String> crossWorkspace = mcpToolCallWithBearer(
                    authorized.parentSessionId(), otherWorkspace.parentRunId(), otherWorkspace.toolCallId(),
                    "read_file", leaseForRun(otherWorkspace.parentRunId(), otherWorkspace.parentSessionId()));
            assertEquals(HttpStatus.FORBIDDEN, crossWorkspace.getStatusCode(), crossWorkspace.getBody());
            assertEquals("RUN_LEASE_SCOPE_DENIED", objectMapper.readTree(crossWorkspace.getBody())
                    .path("code").asText());
            assertEquals(crossWorkspaceAttemptsBefore, invocationAttemptCount(otherWorkspace.invocationId()),
                    "cross-workspace rejection must not create an attempt");
            ChatRun terminalRun = chatRunRepository.findById(UUID.fromString(authorized.parentRunId()))
                    .orElseThrow();
            terminalRun.setStatus("completed");
            terminalRun.setTerminalAt(Instant.now());
            chatRunRepository.saveAndFlush(terminalRun);
            assertMcpCallRejectedWithCodedEnvelopeWithoutRuntime(authorized.parentSessionId(), authorized.parentRunId(),
                    authorized.toolCallId(), "read_file", runtimePath, runtime);
            ParentFixture revoked = fixture("read_file", "{\"path\":\"revoked.md\"}");
            revokeReadGrant();
            assertMcpCallRejectedWithCodedEnvelopeWithoutRuntime(revoked.parentSessionId(), revoked.parentRunId(),
                    revoked.toolCallId(), "read_file", runtimePath, runtime);
            assertEquals(attemptsAfterAllow, invocationAttemptCount(authorized.invocationId()),
                    "denied caller contexts must not start additional MCP attempts");
            assertEquals(approvalsBefore, approvalCount(authorized.parentSessionId()),
                    "denied caller contexts must not create approvals");
        } finally {
            ReflectionTestUtils.setField(mcpProxyController, "runtimeBaseUrl", originalRuntimeUrl);
            cacheTimestamps.remove(workspaceId);
            if (oldCacheTimestamp != null) {
                cacheTimestamps.put(workspaceId, oldCacheTimestamp);
            }
            toolCache.remove(workspaceId);
            if (oldWorkspaceCache != null) {
                toolCache.put(workspaceId, oldWorkspaceCache);
            }
            runtime.stop();
        }
    }
}
