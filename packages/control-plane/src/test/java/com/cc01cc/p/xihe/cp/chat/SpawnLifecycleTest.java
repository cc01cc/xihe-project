package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.support.TestAgentPrincipals;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import com.cc01cc.p.xihe.cp.AbstractIntegrationTest;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgentId;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionService;
import tools.jackson.databind.ObjectMapper;
import com.cc01cc.p.xihe.cp.support.TestWorkspaceCleanup;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpawnLifecycleTest extends AbstractIntegrationTest {
    private static final long BOUNDED_CLOSE_MAX_MS = 10_000;
    @Autowired
    private ChatSubmissionService submissionService;
    @Autowired
    private ChatRunCancellationService cancellationService;
    @Autowired
    private SessionService sessionService;
    @Autowired
    private ChatRunRepository chatRunRepository;
    @Autowired
    private MessageRepository messageRepository;
    @Autowired
    private SessionRepository sessionRepository;
    @Autowired
    private com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository providerConnectionRepository;
    @Autowired
    private com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService apiRequestTemplates;
    @Autowired
    private WorkspaceRepository workspaceRepository;
    @Autowired
    private WorkspaceFixture workspaceFixture;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private AgentPrincipalRepository agentPrincipalRepository;
    @Autowired
    private WorkspaceAgentRepository workspaceAgentRepository;
    @Autowired
    private AuthorizationGrantRepository grantRepository;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository mcpInvocationRepository;
    @Autowired
    private RunWakeupService runWakeupService;
    @Autowired
    private com.cc01cc.p.xihe.cp.context.service.EventStoreService eventStoreService;
    @Autowired
    private com.cc01cc.p.xihe.cp.chat.service.BranchPathService branchPathService;
    @Autowired
    private ChatRunTerminalService chatRunTerminalService;
    private String userId;
    private String workspaceId;
    private UUID principalId;
    private final java.util.List<String> fixtureRunIds = new java.util.ArrayList<>();
    @AfterEach
    void cleanFixtures() {
        if (workspaceId != null) {
            SpawnTestSupport.clearForWorkspace(mcpInvocationRepository, jdbcTemplate, workspaceId, fixtureRunIds);
            fixtureRunIds.clear();
        }
        dropSpawnRunFailureTrigger();
        if (workspaceId != null) {
            deleteWorkspaceSessions();
        }
        if (principalId != null && workspaceId != null
                && workspaceAgentRepository.existsById(
                        new WorkspaceAgentId(principalId, UUID.fromString(workspaceId)))) {
            workspaceAgentRepository.deleteById(new WorkspaceAgentId(principalId, UUID.fromString(workspaceId)));
        }
        if (principalId != null) {
            grantRepository.deleteAll(grantRepository.findBySubjectTypeAndSubjectId(
                    "agent_principal", principalId));
            agentPrincipalRepository.deleteById(principalId);
        }
        if (workspaceId != null) {
            TestWorkspaceCleanup.deleteWorkspace(jdbcTemplate, UUID.fromString(workspaceId));
        }
        if (userId != null) {
            userRepository.deleteById(UUID.fromString(userId));
        }
        userId = null;
        workspaceId = null;
        principalId = null;
    }
    @Test
    void spawnCreationTransactionFailureRollsBackChildSessionRunLinkAndAudit() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"rollback\"}");
        int sessionsBefore = sessionCount();
        int runsBefore = runCount();
        int spawnAuditsBefore = agentSpawnAuditCount();
        assertTrue(mcpInvocationRepository.findById(parent.invocationId()).isPresent(),
                "the parent invocation is the durable spawn caller");
        installSpawnRunFailureTrigger(parent.toolCallId);
        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> spawnDirect(parent.parentRunId, parent.toolCallId));
        dropSpawnRunFailureTrigger();
        assertTrue(messagesContain(failure, "injected spawn rollback"),
                "the spawn must fail on the injected DB error, not on an earlier gate: " + failure);
        ChatRun parentAfterRollback = chatRunRepository.findById(UUID.fromString(parent.parentRunId)).orElseThrow();
        assertEquals("running", parentAfterRollback.getStatus(),
                "the parent suspension must roll back with the child insert");
        assertEquals(null, parentAfterRollback.getAwaitingChildRunId(),
                "a rolled-back spawn must not leave a dangling awaiting child id");
        assertEquals(null, parentAfterRollback.getAwaitingChildToolCallId(),
                "a rolled-back spawn must not leave a dangling awaiting tool call id");
        assertEquals(sessionsBefore, sessionCount(),
                "the child Session (provenance + snapshot) must roll back with the transaction");
        assertEquals(runsBefore, runCount(), "the child ChatRun must roll back with the transaction");
        assertEquals(spawnAuditsBefore, agentSpawnAuditCount(), "the spawn audit row must roll back");
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE idempotency_key = ?", Integer.class, parent.toolCallId),
                "no ChatRun row may survive for the failed spawn key");
        ChatSubmissionService.SpawnResult retried = spawnDirect(parent.parentRunId, parent.toolCallId);
        assertNotNull(retried.runId(), "after rollback the same parent item must be spawnable again");
        assertEquals(sessionsBefore + 1, sessionCount(), "the retry commits exactly one child Session");
        assertEquals(runsBefore + 1, runCount(), "the retry commits exactly one child ChatRun");
        ChatRun retriedChild = chatRunRepository.findById(UUID.fromString(retried.runId())).orElseThrow();
        assertEquals(parent.parentRunId, retriedChild.getWaitingOnRunId(),
                "the retry writes the child waiting link");
        assertEquals(parent.toolCallId, retriedChild.getWaitingToolCallId());
        ChatRun parentAfterRetry = chatRunRepository.findById(UUID.fromString(parent.parentRunId)).orElseThrow();
        assertEquals(RunWakeupService.AWAITING_CHILD_STATUS, parentAfterRetry.getStatus(),
                "the retry writes the parent suspension in the same spawn transaction");
        assertEquals(retried.runId(), parentAfterRetry.getAwaitingChildRunId());
        assertEquals(parent.toolCallId, parentAfterRetry.getAwaitingChildToolCallId());
    }
    @Test
    void stopParentCancelsActiveSpawnChildWithinBoundedClose() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"bounded close\"}");
        ChatSubmissionService.SpawnResult child = spawnDirect(parent.parentRunId, parent.toolCallId);
        assertNotNull(child.runId());
        ChatRun childRun = chatRunRepository.findById(UUID.fromString(child.runId())).orElseThrow();
        childRun.setLeaseOwner("stuck-relay");
        childRun.setLeaseExpiresAt(Instant.now().plusSeconds(600));
        chatRunRepository.saveAndFlush(childRun);
        String previousAgentUrl = (String) ReflectionTestUtils.getField(cancellationService, "agentUrl");
        ReflectionTestUtils.setField(cancellationService, "agentUrl", "http://127.0.0.1:1/chat");
        ch.qos.logback.classic.Logger cancelLogger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(
                        ChatRunCancellationService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        cancelLogger.addAppender(appender);
        ChatRunCancellationService.CancelClaim claim;
        long started = System.nanoTime();
        try {
            claim = cancellationService.cancelSerialized(
                    parent.parentRunId, parent.parentSessionId, userId, workspaceId, "v4_bounded_close");
        } finally {
            cancelLogger.detachAppender(appender);
            ReflectionTestUtils.setField(cancellationService, "agentUrl", previousAgentUrl);
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertEquals(ChatRunCancellationService.CancelOutcome.CLAIMED, claim.outcome());
        assertEquals("cancelled", runStatus(parent.parentRunId), "the stopped parent reaches its terminal state");
        ChatRun cancelledChild = chatRunRepository.findById(UUID.fromString(child.runId())).orElseThrow();
        assertEquals("cancelled", cancelledChild.getStatus(),
                "stop propagation must cancel the active spawn child");
        assertNotNull(cancelledChild.getTerminalAt(), "the child terminal transaction commits terminal_at");
        assertTrue(elapsedMs <= BOUNDED_CLOSE_MAX_MS,
                "stop propagation must close within a bounded wait, took ms=" + elapsedMs);
        assertTrue(chatRunRepository.findBySessionIdAndStatusIn(
                        child.sessionId(), ChatRunCancellationService.NON_TERMINAL_STATUSES).isEmpty(),
                "no dangling active child run may remain after the stop");
        String logs = appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .collect(Collectors.joining("\n"));
        assertTrue(logs.contains("session_delete_sse_wait_timeout"), logs);
        assertTrue(logs.contains("waitTimeoutMs=2000"), logs);
    }
    @Test
    void deletingParentSessionLetsChildRunTerminateIndependently() {
        ParentFixture parent = fixture("spawn_agent", "{\"prompt\":\"delete parent terminal\"}");
        ChatSubmissionService.SpawnResult child = spawnDirect(parent.parentRunId, parent.toolCallId);
        assertNotNull(child.runId());
        sessionService.delete(parent.parentSessionId, userId, workspaceId);
        assertTrue(sessionRepository.findById(UUID.fromString(parent.parentSessionId)).isEmpty(),
                "the parent Session is deleted");
        assertTrue(chatRunRepository.findById(UUID.fromString(parent.parentRunId)).isEmpty(),
                "the parent Session's own runs cascade with it");
        assertTrue(mcpInvocationRepository.findById(parent.invocationId()).isEmpty(),
                "the parent Session's invocation history is removed with its owner");
        Session childSession = sessionRepository.findById(UUID.fromString(child.sessionId())).orElseThrow();
        assertEquals(Session.KIND_SPAWN, childSession.getKind());
        assertEquals(UUID.fromString(parent.parentSessionId), childSession.getSpawnedFromSessionId(),
                "provenance is a plain reference; deleting the parent never cascades to the child");
        assertEquals("accepted", runStatus(child.runId()),
                "the child run keeps running independently of the deleted parent");
        ch.qos.logback.classic.Logger terminalLogger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ChatRunTerminalService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        terminalLogger.addAppender(appender);
        ChatRunCancellationService.CancelClaim claim;
        try {
            claim = cancellationService.cancelSerialized(
                    child.runId(), child.sessionId(), userId, workspaceId, "v4_child_after_parent_delete");
        } finally {
            terminalLogger.detachAppender(appender);
        }
        assertEquals(ChatRunCancellationService.CancelOutcome.CLAIMED, claim.outcome());
        ChatRun childRun = chatRunRepository.findById(UUID.fromString(child.runId())).orElseThrow();
        assertEquals("cancelled", childRun.getStatus(),
                "the orphaned child run must still reach a terminal state on its own");
        assertNotNull(childRun.getTerminalAt(), "child-local terminal commit writes terminal_at");
        String logs = appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .collect(Collectors.joining("\n"));
        assertTrue(logs.contains("derived_parent_missing"),
                "child-local terminal with a deleted parent must log the documented diagnostic: " + logs);
        assertTrue(sessionRepository.findById(UUID.fromString(child.sessionId())).isPresent(),
                "the child Session survives both the parent deletion and its own run terminal");
    }
    private void deleteWorkspaceSessions() {
        try {
            Awaitility.await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100))
                    .until(() -> {
                        try {
                            TestWorkspaceCleanup.deleteWorkspaceData(jdbcTemplate, workspaceId);
                            return true;
                        } catch (PessimisticLockingFailureException e) {
                            return false;
                        }
                    });
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            throw new AssertionError(
                    "workspace session cleanup did not converge under capture/lock contention", e);
        }
    }
    private record ParentFixture(String parentSessionId, String parentRunId,
                                 String toolCallId, UUID invocationId) {}
    @Test
    void spawnRefusesParentSessionWithoutAgentPrincipal() {
        ensureWorkspace();
        Session parent = newParentSession("Spawn null-principal parent");
        ChatBindingTestSupport.bindNewChatConnection(parent, providerConnectionRepository,
                apiRequestTemplates, userId);
        sessionRepository.saveAndFlush(parent);
        String parentRunId = saveRun(parent, "running");
        jdbcTemplate.update("UPDATE chat_runs SET agent_principal_id = NULL WHERE id = CAST(? AS UUID)", parentRunId);
        String toolCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(mcpInvocationRepository, parent.getId().toString(),
                parentRunId, workspaceId, userId, toolCallId, ChatSubmissionService.SPAWN_TOOL_NAME,
                "{\"prompt\":\"child task\"}");
        ChatSubmissionService.SpawnInvocation invocation =
                submissionService.prepareSpawnInvocation(parentRunId, toolCallId);
        CpApiException refused = assertThrows(CpApiException.class,
                () -> submissionService.createSpawnFromParent(parentRunId, toolCallId,
                        new ChatSubmissionService.SpawnAuthorization(invocation.authorizationBody(),
                                null, null)));
        assertEquals("SPAWN_PARENT_PRINCIPAL_MISSING", refused.getCode());
        assertEquals(HttpStatus.CONFLICT, refused.getStatus());
        assertTrue(chatRunRepository.findAll().stream()
                        .noneMatch(run -> ChatRun.ORIGIN_SPAWN.equals(run.getOrigin())),
                "no NULL-principal spawn run may be written");
    }
    @Test
    void secondSpawnIsAllowedWithinTheTreeBudgetAndReplayStillReturnsTheFirstChild() {
        ParentFixture parent = fixture(ChatSubmissionService.SPAWN_TOOL_NAME, "{\"prompt\":\"first child\"}");
        ChatSubmissionService.SpawnResult first = spawnDirect(parent.parentRunId(), parent.toolCallId());
        ChatRun parentAfterFirst = chatRunRepository.findById(UUID.fromString(parent.parentRunId())).orElseThrow();
        assertEquals(RunWakeupService.AWAITING_CHILD_STATUS, parentAfterFirst.getStatus(),
                "the first spawn suspends the parent on its single child");
        assertEquals(first.runId(), parentAfterFirst.getAwaitingChildRunId());
        assertEquals(parent.toolCallId(), parentAfterFirst.getAwaitingChildToolCallId());
        ChatSubmissionService.SpawnResult replay = spawnDirect(parent.parentRunId(), parent.toolCallId());
        assertEquals(first.runId(), replay.runId(), "same toolCallId must replay the existing child");
        ChatRun parentAfterReplay = chatRunRepository.findById(UUID.fromString(parent.parentRunId())).orElseThrow();
        assertEquals(RunWakeupService.AWAITING_CHILD_STATUS, parentAfterReplay.getStatus());
        assertEquals(first.runId(), parentAfterReplay.getAwaitingChildRunId());
        assertEquals(parent.toolCallId(), parentAfterReplay.getAwaitingChildToolCallId());
        String secondCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(mcpInvocationRepository, parent.parentSessionId(),
                parent.parentRunId(), workspaceId, userId, secondCallId,
                ChatSubmissionService.SPAWN_TOOL_NAME, "{\"prompt\":\"second child\"}");
        ChatSubmissionService.SpawnInvocation second =
                submissionService.prepareSpawnInvocation(parent.parentRunId(), secondCallId);
        ChatSubmissionService.SpawnResult secondChild = submissionService.createSpawnFromParent(
                parent.parentRunId(), secondCallId,
                new ChatSubmissionService.SpawnAuthorization(second.authorizationBody(), null, null));
        assertNotNull(secondChild.runId());
        assertNotEquals(first.runId(), secondChild.runId(),
                "a second tool call creates its own child while the tree budget allows it");
        fixtureRunIds.add(secondChild.runId());
        long spawnChildren = chatRunRepository.findAll().stream()
                .filter(run -> ChatRun.ORIGIN_SPAWN.equals(run.getOrigin()))
                .filter(run -> parent.parentRunId().equals(run.getWaitingOnRunId()))
                .count();
        assertEquals(2, spawnChildren,
                "both children stay linked to the parent through waiting_on_run_id");
        ChatRun parentAfterSecond = chatRunRepository.findById(UUID.fromString(parent.parentRunId())).orElseThrow();
        assertEquals(RunWakeupService.AWAITING_CHILD_STATUS, parentAfterSecond.getStatus(),
                "the fan-out leaves the parent suspended");
        assertEquals(first.runId(), parentAfterSecond.getAwaitingChildRunId(),
                "the scalar mirror keeps the first child as the wake anchor");
        assertEquals(parent.toolCallId(), parentAfterSecond.getAwaitingChildToolCallId(),
                "the scalar tool-call mirror is not overwritten by a later child");
    }
    @Test
    void multiChildJoinWaitsForEveryLiveChildAndWakesOnlyAfterTheLastOne() {
        ParentFixture parent = fixture(ChatSubmissionService.SPAWN_TOOL_NAME, "{\"prompt\":\"join child one\"}");
        ChatSubmissionService.SpawnResult first = spawnDirect(parent.parentRunId(), parent.toolCallId());
        String secondCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(mcpInvocationRepository, parent.parentSessionId(),
                parent.parentRunId(), workspaceId, userId, secondCallId,
                ChatSubmissionService.SPAWN_TOOL_NAME, "{\"prompt\":\"join child two\"}");
        ChatSubmissionService.SpawnInvocation secondInvocation = submissionService.prepareSpawnInvocation(
                parent.parentRunId(), secondCallId);
        ChatSubmissionService.SpawnResult second = submissionService.createSpawnFromParent(
                parent.parentRunId(), secondCallId,
                new ChatSubmissionService.SpawnAuthorization(
                        secondInvocation.authorizationBody(), null, null));
        fixtureRunIds.add(second.runId());
        ChatRunTerminalService.TerminalResult firstTerminal = chatRunTerminalService.terminalize(
                new ChatRunTerminalService.TerminalRequest(first.runId(), java.util.List.of("accepted"), "succeeded",
                        "success", null, null, 0, 0, ChatRunTerminalService.TerminalSource.STREAM, null));
        assertEquals(ChatRunTerminalService.Outcome.COMMITTED, firstTerminal.outcome());
        ChatRun afterFirst = chatRunRepository.findById(UUID.fromString(parent.parentRunId())).orElseThrow();
        assertEquals(RunWakeupService.AWAITING_CHILD_STATUS,
                afterFirst.getStatus(),
                "one live child keeps the parent in the join");
        assertEquals(first.runId(), afterFirst.getAwaitingChildRunId(),
                "the scalar anchor is compatibility metadata, not the join decision");
        ChatRunTerminalService.TerminalResult secondTerminal = chatRunTerminalService.terminalize(
                new ChatRunTerminalService.TerminalRequest(second.runId(), java.util.List.of("accepted"), "succeeded",
                        "success", null, null, 0, 0, ChatRunTerminalService.TerminalSource.STREAM, null));
        assertEquals(ChatRunTerminalService.Outcome.COMMITTED, secondTerminal.outcome());
        ChatRun afterLast = chatRunRepository.findById(UUID.fromString(parent.parentRunId())).orElseThrow();
        assertEquals("queued", afterLast.getStatus(), "the last child terminal event wakes the parent exactly once");
        assertEquals(null, afterLast.getAwaitingChildRunId());
        Integer joined = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_run_child_joins "
                        + "WHERE parent_run_id = ? AND state = 'joined'",
                Integer.class, UUID.fromString(parent.parentRunId()));
        assertEquals(2, joined, "both children are durably projected as joined");
    }
    @Test
    void forkContextModeCopiesVisibleParentHistoryIntoTheSpawnChild() {
        ParentFixture parent = fixture(ChatSubmissionService.SPAWN_TOOL_NAME,
                "{\"prompt\":\"fork child\",\"contextMode\":\"fork\"}");
        ChatRun parentRun = chatRunRepository.findById(UUID.fromString(parent.parentRunId())).orElseThrow();
        String branchId = parentRun.getBranchId();
        String historyRunId = UUID.randomUUID().toString();
        ChatRun historyRun = new ChatRun(historyRunId, parent.parentSessionId(), userId, workspaceId,
                "spawn-fork-history-" + historyRunId, "b".repeat(64),
                "provider", "model", "workspace", "succeeded");
        historyRun.setBranchId(branchId);
        historyRun.setTerminalAt(Instant.now());
        historyRun.setTerminalOutcome("success");
        historyRun = chatRunRepository.saveAndFlush(historyRun);
        Message priorUser = new Message(parent.parentSessionId(), MessageRole.USER, "prior prompt");
        priorUser.setRunId(historyRunId);
        priorUser.setBranchId(branchId);
        priorUser = messageRepository.saveAndFlush(priorUser);
        Message priorAssistant = new Message(parent.parentSessionId(), MessageRole.ASSISTANT, "prior answer");
        priorAssistant.setRunId(historyRunId);
        priorAssistant.setBranchId(branchId);
        priorAssistant = messageRepository.saveAndFlush(priorAssistant);
        historyRun.setUserMessageId(priorUser.getId().toString());
        historyRun.setAssistantMessageId(priorAssistant.getId().toString());
        chatRunRepository.saveAndFlush(historyRun);
        eventStoreService.append(parent.parentSessionId(), workspaceId, userId, "prompt.admitted",
                java.util.Map.of("message", java.util.Map.of("role", "human", "content", "prior prompt")),
                historyRunId, branchId);
        eventStoreService.append(parent.parentSessionId(), workspaceId, userId, "assistant.responded",
                java.util.Map.of("message", java.util.Map.of("role", "ai", "content", "prior answer")),
                historyRunId, branchId);
        Message currentPrompt = new Message(parent.parentSessionId(), MessageRole.USER, "spawn turn");
        currentPrompt.setRunId(parent.parentRunId());
        currentPrompt.setBranchId(branchId);
        currentPrompt = messageRepository.saveAndFlush(currentPrompt);
        parentRun.setUserMessageId(currentPrompt.getId().toString());
        chatRunRepository.saveAndFlush(parentRun);
        eventStoreService.append(parent.parentSessionId(), workspaceId, userId, "prompt.admitted",
                java.util.Map.of("message", java.util.Map.of("role", "human", "content", "spawn turn")),
                parent.parentRunId(), branchId);
        ChatSubmissionService.SpawnResult child = spawnDirect(parent.parentRunId(), parent.toolCallId());
        java.util.List<Message> copied = messageRepository.findBySessionIdOrderByCreatedAtAsc(child.sessionId());
        assertEquals(java.util.Set.of("prior prompt", "prior answer", "spawn turn"),
                copied.stream().limit(3).map(Message::getContent).collect(java.util.stream.Collectors.toSet()),
                "fork must copy the visible parent prefix before the child prompt is persisted");
        assertEquals("fork child", copied.getLast().getContent(),
                "the child prompt remains the final message after the inherited prefix");
        assertEquals(Session.KIND_SPAWN,
                sessionRepository.findById(UUID.fromString(child.sessionId())).orElseThrow().getKind(),
                "fork context mode must remain a spawn child, not a second fork Session");
        boolean hasSeed = eventStoreService.read(child.sessionId(), 0L,
                        branchPathService.rootVisibility(child.sessionId())).stream()
                .filter(event -> "session.forked".equals(event.getEventType()))
                .anyMatch(event -> event.getPayload().contains("\"summary_seed\""));
        assertTrue(hasSeed, "fork must persist the Agent-readable summary seed");
    }
    @Test
    void spawnWritesSingleChildAwaitingMirrorAndItRoundTripsThroughTheDatabase() {
        ParentFixture parent = fixture(ChatSubmissionService.SPAWN_TOOL_NAME,
                "{\"prompt\":\"single child wait\"}");
        ChatSubmissionService.SpawnResult child = spawnDirect(parent.parentRunId(), parent.toolCallId());
        ChatRun reloaded = chatRunRepository.findById(UUID.fromString(parent.parentRunId())).orElseThrow();
        assertEquals(RunWakeupService.AWAITING_CHILD_STATUS, reloaded.getStatus(),
                "awaiting_child must remain a non-terminal status the recovery scan can see");
        assertEquals(child.runId(), reloaded.getAwaitingChildRunId(),
                "the parent-side mirror must round-trip, otherwise no wakeup can find the parent");
        assertEquals(parent.toolCallId(), reloaded.getAwaitingChildToolCallId(),
                "the tool-call half must round-trip so a wakeup stays bound to one spawn_agent call");
        ChatRun childRun = chatRunRepository.findById(UUID.fromString(child.runId())).orElseThrow();
        assertEquals(parent.parentRunId(), childRun.getWaitingOnRunId(),
                "the child-side link points at the same single parent run");
        assertEquals(parent.toolCallId(), childRun.getWaitingToolCallId(),
                "the child-side link points at the same single tool call");
        assertTrue(ChatRunCancellationService.NON_TERMINAL_STATUSES.contains(
                        RunWakeupService.AWAITING_CHILD_STATUS),
                "a suspended parent is cancellable, admission-counted and UI-visible: it is non-terminal");
    }
    @Test
    void childTerminalWakesSingleChildParentToQueuedAndRepeatedWakeIsIdempotent() {
        ParentFixture parent = fixture(ChatSubmissionService.SPAWN_TOOL_NAME,
                "{\"prompt\":\"await child\"}");
        ChatSubmissionService.SpawnResult child = spawnDirect(parent.parentRunId(), parent.toolCallId());
        ChatRun suspended = chatRunRepository.findById(UUID.fromString(parent.parentRunId())).orElseThrow();
        assertEquals(RunWakeupService.AWAITING_CHILD_STATUS, suspended.getStatus(),
                "the spawn transaction supplies the suspension; no SQL fixture is used");
        assertEquals(child.runId(), suspended.getAwaitingChildRunId());
        assertEquals(parent.toolCallId(), suspended.getAwaitingChildToolCallId());
        ChatRunTerminalService.TerminalResult terminal = chatRunTerminalService.terminalize(
                new ChatRunTerminalService.TerminalRequest(child.runId(), java.util.List.of("accepted"),
                        "succeeded", "success", null, null, 0, 0,
                        ChatRunTerminalService.TerminalSource.STREAM, null));
        assertEquals(ChatRunTerminalService.Outcome.COMMITTED, terminal.outcome(),
                "the child terminal transition must commit before the wakeup can be observed");
        ChatRun woken = chatRunRepository.findById(UUID.fromString(parent.parentRunId())).orElseThrow();
        assertEquals("queued", woken.getStatus(), "the woken parent must be dispatchable again");
        assertEquals(null, woken.getAwaitingChildRunId(), "the mirror is cleared by the wake itself");
        assertEquals(null, woken.getAwaitingChildToolCallId());
        assertEquals(RunWakeupService.WakeOutcome.NO_WAKEUP, runWakeupService.wakeParentOfChild(child.runId()),
                "a second wakeup must be a no-op: the parent already left awaiting_child");
        ChatRun stillQueued = chatRunRepository.findById(UUID.fromString(parent.parentRunId())).orElseThrow();
        assertEquals("queued", stillQueued.getStatus(), "a repeated wake must not change the parent status");
        assertEquals(null, stillQueued.getAwaitingChildRunId());
        assertEquals(null, stillQueued.getAwaitingChildToolCallId());
    }
    @Test
    void restartReconciliationKeepsSingleChildParentSuspendedWhileChildRuns() {
        ParentFixture parent = fixture(ChatSubmissionService.SPAWN_TOOL_NAME,
                "{\"prompt\":\"restart single child\"}");
        ChatSubmissionService.SpawnResult child = spawnDirect(parent.parentRunId(), parent.toolCallId());
        ChatRun suspendedParent = chatRunRepository.findById(UUID.fromString(parent.parentRunId())).orElseThrow();
        assertEquals(RunWakeupService.WakeOutcome.STILL_WAITING,
                runWakeupService.reconcileAfterRestart(suspendedParent),
                "a running child means the parent stays suspended, not terminalized");
        assertEquals(RunWakeupService.AWAITING_CHILD_STATUS, runStatus(parent.parentRunId()),
                "the restart pass must not move a still-waiting parent");
        assertEquals("accepted", runStatus(child.runId()), "the child is untouched by reconciliation");
        ChatRun stillWaiting = chatRunRepository.findById(UUID.fromString(parent.parentRunId())).orElseThrow();
        assertEquals(child.runId(), stillWaiting.getAwaitingChildRunId(),
                "the parent keeps waiting on the original single child");
        assertEquals(parent.toolCallId(), stillWaiting.getAwaitingChildToolCallId());
    }
    private ParentFixture fixture(String toolName, String argumentsPreview) {
        ensureWorkspace();
        Session parentSession = newParentSession(
                "Spawn lifecycle parent " + UUID.randomUUID().toString().substring(0, 8));
        ChatBindingTestSupport.bindNewChatConnection(parentSession, providerConnectionRepository, apiRequestTemplates, userId);
        sessionRepository.saveAndFlush(parentSession);
        bindPrimaryParticipant(parentSession.getId().toString(), principalId.toString());
        String parentRunId = saveRun(parentSession, "running");
        String toolCallId = UUID.randomUUID().toString();
        SpawnTestSupport.seedAgentInvocation(mcpInvocationRepository,
                parentSession.getId().toString(), parentRunId, workspaceId, userId,
                toolCallId, toolName, argumentsPreview);
        UUID invocationId = mcpInvocationRepository.findByRunIdAndToolCallIdAndSource(
                parentRunId, toolCallId, "agent").orElseThrow().getId();
        return new ParentFixture(parentSession.getId().toString(), parentRunId,
                toolCallId, invocationId);
    }
    private Session newParentSession(String title) {
        Session session = new Session(workspaceId, userId, title);
        session.setId(UUID.randomUUID());
        tools.jackson.databind.node.ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.putObject("values");
        session.setConfigSnapshot(snapshot);
        return session;
    }
    private ChatSubmissionService.SpawnResult spawnDirect(String parentRunId, String toolCallId) {
        ChatSubmissionService.SpawnInvocation invocation =
                submissionService.prepareSpawnInvocation(parentRunId, toolCallId);
        ChatSubmissionService.SpawnResult created = submissionService.createSpawnFromParent(parentRunId, toolCallId,
                new ChatSubmissionService.SpawnAuthorization(invocation.authorizationBody(), null, null));
        fixtureRunIds.add(created.runId());
        return created;
    }
    private String saveRun(Session session, String status) {
        String runId = UUID.randomUUID().toString();
        chatRunRepository.saveAndFlush(new ChatRun(
                runId, session.getId().toString(), userId, workspaceId,
                "spawn-lifecycle-submit-" + runId, "spawn-lifecycle-hash-" + runId,
                "provider", "model", "workspace", status));
        jdbcTemplate.update("UPDATE chat_runs SET agent_principal_id = CAST(? AS UUID) WHERE id = CAST(? AS UUID)", principalId.toString(), runId);
        fixtureRunIds.add(runId);
        return runId;
    }
    private void ensureWorkspace() {
        if (userId != null) {
            return;
        }
        User user = userRepository.save(new User("spawn-lifecycle-" + UUID.randomUUID() + "@test.com",
                "hash", "Spawn lifecycle test"));
        userId = user.getId().toString();
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Spawn lifecycle test", userId);
        workspaceId = workspace.getId().toString();
        workspaceFixture.bindWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER);
        AgentPrincipal principal = TestAgentPrincipals.newUserAgentPrincipal(UUID.fromString(userId));
        principal.setName("Spawn lifecycle principal");
        principal.setCreatedByUserId(userId);
        principal.setAgentOwnerUserId(UUID.fromString(userId));
        var snapshot = objectMapper.createObjectNode();
        snapshot.set("permissions", objectMapper.createArrayNode());
        principal.setTemplateSnapshot(snapshot);
        principal = agentPrincipalRepository.saveAndFlush(principal);
        principalId = principal.getId();
        workspaceAgentRepository.saveAndFlush(
                new WorkspaceAgent(principalId.toString(), workspaceId, capNode()));
    }
    private tools.jackson.databind.node.ArrayNode capNode() {
        tools.jackson.databind.node.ArrayNode cap = objectMapper.createArrayNode();
        tools.jackson.databind.node.ObjectNode atom = objectMapper.createObjectNode();
        atom.put("actionClass", "read");
        cap.add(atom);
        return cap;
    }
    private void installSpawnRunFailureTrigger(String idempotencyKey) {
        jdbcTemplate.execute("CREATE OR REPLACE FUNCTION xihe_test_spawn_rollback_guard() RETURNS trigger "
                + "LANGUAGE plpgsql AS $$ BEGIN "
                + "RAISE EXCEPTION 'injected spawn rollback %', NEW.idempotency_key; END $$");
        jdbcTemplate.execute("CREATE TRIGGER xihe_test_spawn_rollback_guard "
                + "BEFORE INSERT ON chat_runs FOR EACH ROW "
                + "WHEN (NEW.idempotency_key = '" + idempotencyKey + "') "
                + "EXECUTE FUNCTION xihe_test_spawn_rollback_guard()");
    }
    private void dropSpawnRunFailureTrigger() {
        try {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS xihe_test_spawn_rollback_guard ON chat_runs");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS xihe_test_spawn_rollback_guard()");
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(SpawnLifecycleTest.class)
                    .warn("spawn rollback trigger cleanup failed: {}", e.getMessage(), e);
        }
    }
    private static boolean messagesContain(Throwable failure, String needle) {
        Throwable current = failure;
        int guard = 0;
        while (current != null && guard++ < 32) {
            if (current.getMessage() != null && current.getMessage().contains(needle)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
    private String runStatus(String runId) {
        return chatRunRepository.findById(UUID.fromString(runId)).orElseThrow().getStatus();
    }
    private int sessionCount() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM sessions WHERE CAST(workspace_id AS VARCHAR) = ?",
                Integer.class, workspaceId);
    }
    private int runCount() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(workspace_id AS VARCHAR) = ?",
                Integer.class, workspaceId);
    }
    private int agentSpawnAuditCount() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'agent_spawn_created'",
                Integer.class);
    }
}
