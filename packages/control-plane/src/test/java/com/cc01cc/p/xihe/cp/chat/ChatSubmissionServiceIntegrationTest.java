package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.List;
import java.util.UUID;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

class ChatSubmissionServiceIntegrationTest extends ChatSubmissionServiceIntegrationTestBase {
    @Test
    void messageWriteFailureRollsBackChatRunWithoutTouchingTheExistingBinding() {
        User user = userRepository.save(new User("chat-submit-" + UUID.randomUUID() + "@test.com", "hash", "Chat Submit"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Chat Submit Workspace", user.getId().toString());
        Session session = new Session(workspace.getId().toString(), user.getId().toString(), "Chat Submit Session");
        session.setId(UUID.randomUUID());
        Session persistedSession = saveBoundChatSession(session, user);
        AgentPrincipal principal = savePrincipal(user);
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principal.getId().toString(),
                workspace.getId().toString(), objectMapper.createArrayNode()));
        workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), user.getId().toString(), WorkspaceRole.OWNER);
        saveBoundSession(persistedSession, principal);
        String runId = UUID.randomUUID().toString();
        doThrow(new IllegalStateException("forced message failure"))
                .when(messageRepository)
                .save(any(Message.class));
        assertThrows(IllegalStateException.class, () -> submit(
                runId, persistedSession, user, workspace, "message", principal.getId().toString()));
        Session rolledBack = sessionRepository.findById(persistedSession.getId()).orElseThrow();
        assertEquals(principal.getId(),
                sessionParticipantRepository.defaultToPrincipalId(rolledBack.getId()).orElse(null),
                "PLAN-0689 A7: the binding predates admission and is not rolled back with the Run");
        assertTrue(chatRunRepository.findById(UUID.fromString(runId)).isEmpty());
        assertTrue(messageRepository.findBySessionIdOrderByCreatedAtAsc(persistedSession.getId().toString()).isEmpty());
    }

    @Test
    void serviceAdmissionWithoutPrimaryDoesNotInventAnAgentResponder() {
        User user = userRepository.save(new User(
                "chat-admission-" + UUID.randomUUID() + "@test.com", "hash", "Admission test"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace(
                "Chat Admission Workspace", user.getId().toString());
        Session session = new Session(workspace.getId().toString(), user.getId().toString(),
                "Admission Session");
        session.setId(UUID.randomUUID());
        Session persistedSession = saveBoundChatSession(session, user);
        String runId = UUID.randomUUID().toString();
        ChatSubmissionService.Submission submission = submit(
                runId, persistedSession, user, workspace, "service-level submission");
        assertNull(submission.run().getAgentPrincipalId(),
                "the persistence service must not invent a responder when the Session has no PRIMARY");
        assertTrue(chatRunRepository.findById(UUID.fromString(runId)).isPresent());
        assertEquals(1, messageRepository.findBySessionIdOrderByCreatedAtAsc(
                persistedSession.getId().toString()).size());
    }

    @Test
    void firstChatUsesThePrimaryParticipantAndIgnoresAClientSuppliedPrincipal() throws Exception {
        User user = userRepository.save(new User("chat-first-bind-" + UUID.randomUUID() + "@test.com", "hash", "First bind test"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Chat First Bind Workspace", user.getId().toString());
        workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), user.getId().toString(), WorkspaceRole.OWNER);
        Session session = new Session(workspace.getId().toString(), user.getId().toString(), "Empty placeholder");
        session.setId(UUID.randomUUID());
        Session persistedSession = saveBoundChatSession(session, user);
        AgentPrincipal principal = savePrincipal(user);
        addPrincipalGrant(principal, user, "read");
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principal.getId().toString(),
                workspace.getId().toString(), objectMapper.readTree(
                "[{\"actionClass\":\"read\"},{\"actionClass\":\"write\"}]")));
        saveBoundSession(persistedSession, principal);
        String runId = UUID.randomUUID().toString();
        ChatSubmissionService.Submission submission = submit(runId, persistedSession, user, workspace,
                "first message", principal.getId().toString());
        assertEquals(UUID.fromString(runId), submission.run().getId());
        Session bound = sessionRepository.findById(persistedSession.getId()).orElseThrow();
        assertEquals(principal.getId(),
                sessionParticipantRepository.defaultToPrincipalId(bound.getId()).orElse(null),
                "PLAN-0689 A7: conversation identity is the session_participants PRIMARY row");
        assertEquals(principal.getId(), submission.run().getAgentPrincipalId(),
                "the Run is stamped with the PRIMARY responder, not with a client-named principal");
        assertTrue(chatRunRepository.findById(UUID.fromString(runId)).isPresent());
        assertEquals(1, messageRepository.findBySessionIdOrderByCreatedAtAsc(persistedSession.getId().toString()).size());
        AgentPrincipal differentPrincipal = savePrincipal(user);
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(differentPrincipal.getId().toString(),
                workspace.getId().toString(), objectMapper.createArrayNode()));
        String mismatchedRunId = UUID.randomUUID().toString();
        ChatSubmissionService.Submission second = submit(mismatchedRunId, persistedSession, user, workspace,
                "must not change identity", differentPrincipal.getId().toString());
        assertEquals(principal.getId(), second.run().getAgentPrincipalId(),
                "A4b removed the run-principal parameter: naming another principal cannot switch the responder");
        assertEquals(principal.getId(),
                sessionParticipantRepository.defaultToPrincipalId(bound.getId()).orElse(null),
                "a later submission never rewrites the PRIMARY participant");
        assertTrue(sessionParticipantRepository.findFirstBySessionIdAndPrincipalId(
                        bound.getId(), differentPrincipal.getId()).isEmpty(),
                "the ignored principal is not added to the roster");
    }

    @Test
    void historicalSessionWithoutPrimaryKeepsTheRunUnattributed() throws Exception {
        User user = userRepository.save(new User("chat-history-bind-" + UUID.randomUUID() + "@test.com", "hash", "History bind test"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Chat History Workspace", user.getId().toString());
        workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), user.getId().toString(), WorkspaceRole.OWNER);
        Session session = new Session(workspace.getId().toString(), user.getId().toString(), "Imported history");
        session.setId(UUID.randomUUID());
        Session persistedSession = saveBoundChatSession(session, user);
        messageRepository.saveAndFlush(new Message(persistedSession.getId().toString(), MessageRole.USER, "Old content"));
        String runId = UUID.randomUUID().toString();
        ChatSubmissionService.Submission submission = submit(
                runId, persistedSession, user, workspace, "new content");
        assertNull(submission.run().getAgentPrincipalId(),
                "imported history without a PRIMARY must keep the Run unattributed");
        assertTrue(sessionParticipantRepository.defaultToPrincipalId(persistedSession.getId()).isEmpty());
        assertTrue(chatRunRepository.findById(UUID.fromString(runId)).isPresent());
        assertEquals(2, messageRepository.findBySessionIdOrderByCreatedAtAsc(
                persistedSession.getId().toString()).size());
    }

    @Test
    void userDirectInvocationSessionKeepsTheRunUnattributed() {
        User user = userRepository.save(new User("chat-user-record-" + UUID.randomUUID() + "@test.com", "hash", "User record test"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace("User Record Workspace", user.getId().toString());
        Session session = saveEmptySession(user, workspace, "User direct operation");
        McpInvocation invocation = new McpInvocation();
        invocation.setId(UUID.randomUUID());
        invocation.setSessionId(session.getId().toString());
        invocation.setWorkspaceId(workspace.getId().toString());
        invocation.setUserId(user.getId().toString());
        invocation.setToolCallId(UUID.randomUUID().toString());
        invocation.setToolName("write_file");
        invocation.setSource(McpInvocation.SOURCE_DIRECT_USER);
        invocation.setStatus(McpInvocation.STATUS_ACTIVE);
        invocation.setArgumentsPreview("{}");
        mcpInvocationRepository.saveAndFlush(invocation);
        String runId = UUID.randomUUID().toString();
        ChatSubmissionService.Submission submission =
                submit(runId, session, user, workspace, "direct-user session submission");
        assertNull(submission.run().getAgentPrincipalId());
        assertTrue(sessionParticipantRepository.defaultToPrincipalId(session.getId()).isEmpty(),
                "a direct-user Session has no Agent PRIMARY to infer");
        assertTrue(chatRunRepository.findById(UUID.fromString(runId)).isPresent());
        assertTrue(mcpInvocationRepository.existsBySessionId(session.getId().toString()));
    }

    @Test
    void toolContextEventSessionKeepsTheRunUnattributed() {
        User user = userRepository.save(new User("chat-tool-event-" + UUID.randomUUID() + "@test.com", "hash", "Tool event test"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Tool Event Workspace", user.getId().toString());
        Session session = saveEmptySession(user, workspace, "User tool event");
        eventStoreService.append(session.getId().toString(), workspace.getId().toString(),
                user.getId().toString(), "tool.called", Map.of("tool", "read_file"));
        String runId = UUID.randomUUID().toString();
        ChatSubmissionService.Submission submission =
                submit(runId, session, user, workspace, "tool-history session submission");
        assertNull(submission.run().getAgentPrincipalId());
        assertTrue(sessionParticipantRepository.defaultToPrincipalId(session.getId()).isEmpty(),
                "tool history is not an Agent responder binding");
        assertTrue(chatRunRepository.findById(UUID.fromString(runId)).isPresent());
    }

    @Test
    void secondCreateIsRejectedWhenTheSessionRunCapIsOne() {
        configService.putLayer("instance", "agent-config",
                Map.of("maxConcurrentRunsPerSession", "1"), "test", null, null);
        try {
            User user = userRepository.save(new User("chat-inflight-" + UUID.randomUUID() + "@test.com", "hash", "In-flight test"));
            Workspace workspace = workspaceFixture.createOwnedWorkspace("Chat In-flight Workspace", user.getId().toString());
            workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), user.getId().toString(), WorkspaceRole.OWNER);
            Session session = new Session(workspace.getId().toString(), user.getId().toString(), "In-flight Session");
            session.setId(UUID.randomUUID());
            Session persistedSession = saveBoundChatSession(session, user);
            AgentPrincipal principal = savePrincipal(user);
            saveBoundSession(persistedSession, principal);
            workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principal.getId().toString(),
                    workspace.getId().toString(), objectMapper.createArrayNode()));
            ChatSubmissionService.Submission first = submit(UUID.randomUUID().toString(),
                    persistedSession, user, workspace, "first message", principal.getId().toString());
            assertTrue(chatRunRepository.findById(first.run().getId()).isPresent());
            String rejectedRunId = UUID.randomUUID().toString();
            CpApiException conflict = assertThrows(CpApiException.class, () -> submit(rejectedRunId,
                    persistedSession, user, workspace, "second message", principal.getId().toString()));
            assertEquals("CHAT_IN_PROGRESS", conflict.getCode());
            assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
            String sessionId = persistedSession.getId().toString();
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?",
                    Integer.class, sessionId));
            List<Message> messages = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
            assertEquals(1, messages.size());
            assertEquals("first message", messages.get(0).getContent());
            assertTrue(chatRunRepository.findById(UUID.fromString(rejectedRunId)).isEmpty());
        } finally {
            configService.deleteKey("instance", "agent-config",
                    "maxConcurrentRunsPerSession", "test", null, null);
        }
    }

    @Test
    void tryCreateScheduled_returnsEmptyWhenTheCapIsFull_andTheCallerTransactionStillCommits() {
        configService.putLayer("instance", "agent-config",
                Map.of("maxConcurrentRunsPerSession", "1"), "test", null, null);
        try {
            User user = userRepository.save(new User("bl283-deferred-" + UUID.randomUUID() + "@test.com", "hash", "BL-283 deferred test"));
            Workspace workspace = workspaceFixture.createOwnedWorkspace("BL-283 Deferred Workspace", user.getId().toString());
            workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), user.getId().toString(), WorkspaceRole.OWNER);
            Session session = new Session(workspace.getId().toString(), user.getId().toString(), "BL-283 Deferred Session");
            session.setId(UUID.randomUUID());
            Session persistedSession = saveBoundChatSession(session, user);
            AgentPrincipal principal = savePrincipal(user);
            saveBoundSession(persistedSession, principal);
            workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principal.getId().toString(),
                    workspace.getId().toString(), objectMapper.createArrayNode()));
            ChatSubmissionService.Submission first = submit(UUID.randomUUID().toString(),
                    persistedSession, user, workspace, "first message", principal.getId().toString());
            assertTrue(chatRunRepository.findById(first.run().getId()).isPresent());
            String sessionId = persistedSession.getId().toString();
            String deferredRunId = UUID.randomUUID().toString();
            String responderParticipantId = sessionParticipantService
                    .participantIdForPrincipal(persistedSession.getId(), principal.getId())
                    .map(UUID::toString).orElse(null);
            TransactionTemplate transaction = new TransactionTemplate(transactionManager);
            transaction.executeWithoutResult(status -> {
                String branchId = branchPathService.ensureRootBranchId(sessionId);
                var deferred = submissionService.tryCreateScheduled(deferredRunId, sessionId,
                        user.getId().toString(), workspace.getId().toString(), branchId,
                        "idem-" + deferredRunId, "request-hash", "provider", "model", "none", null, null,
                        "lease-owner", UUID.randomUUID().toString(), "deferred wake prompt", "[]",
                        java.util.List.of(), responderParticipantId,
                        com.cc01cc.p.xihe.cp.chat.entity.Message.VISIBILITY_INTERNAL);
                assertTrue(deferred.isEmpty(),
                        "a full cap must answer as a value (empty), not as a thrown exception");
                jdbcTemplate.update("UPDATE sessions SET title = ? WHERE id = CAST(? AS UUID)",
                        "bl283-committed", sessionId);
            });
            assertEquals("bl283-committed", jdbcTemplate.queryForObject(
                    "SELECT title FROM sessions WHERE id = CAST(? AS UUID)", String.class, sessionId),
                    "the caller transaction must commit — a rollback-only marker would have thrown "
                            + "UnexpectedRollbackException instead");
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?",
                    Integer.class, sessionId), "the deferred attempt must not create a run row");
            assertTrue(chatRunRepository.findById(UUID.fromString(deferredRunId)).isEmpty());
        } finally {
            configService.deleteKey("instance", "agent-config",
                    "maxConcurrentRunsPerSession", "test", null, null);
        }
    }

    @Test
    void secondCreateIsAdmittedWhileTheFirstRunIsStillInFlight() {
        User user = userRepository.save(new User("chat-parallel-" + UUID.randomUUID() + "@test.com", "hash", "Parallel test"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Chat Parallel Workspace", user.getId().toString());
        workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), user.getId().toString(), WorkspaceRole.OWNER);
        Session session = new Session(workspace.getId().toString(), user.getId().toString(), "Parallel Session");
        session.setId(UUID.randomUUID());
        Session persistedSession = saveBoundChatSession(session, user);
        AgentPrincipal principal = savePrincipal(user);
        saveBoundSession(persistedSession, principal);
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principal.getId().toString(),
                workspace.getId().toString(), objectMapper.createArrayNode()));
        ChatSubmissionService.Submission first = submit(UUID.randomUUID().toString(),
                persistedSession, user, workspace, "first message", principal.getId().toString());
        ChatSubmissionService.Submission second = submit(UUID.randomUUID().toString(),
                persistedSession, user, workspace, "second message", principal.getId().toString());
        assertNotNull(first.run().getId());
        assertNotNull(second.run().getId());
        String sessionId = persistedSession.getId().toString();
        assertEquals(2, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ?",
                Integer.class, sessionId));
        assertEquals(2, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM chat_runs WHERE CAST(session_id AS VARCHAR) = ? "
                        + "AND status IN ('accepted','queued','running','streaming',"
                        + "'awaiting_approval','dispatching','cancelling')",
                Integer.class, sessionId),
                "both admitted runs stay non-terminal until they are dispatched/terminalized");
        List<Message> messages = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
        assertEquals(2, messages.size());
        assertEquals(List.of("first message", "second message"),
                messages.stream().map(Message::getContent).toList());
    }

    @Test
    void createClaimsPendingInboxAndLaterRunDoesNotTakeItOver() throws Exception {
        PendingInboxFixture fixture = createPendingInboxFixture("claim");
        String firstRunId = UUID.randomUUID().toString();
        ChatSubmissionService.Submission first = submit(firstRunId, fixture.session(), fixture.user(),
                fixture.workspace(), "consume first inbox", fixture.principal().getId().toString());
        assertEquals(UUID.fromString(firstRunId), first.run().getId());
        assertEquals(firstRunId, claimedRunId(fixture.inboxId()),
                "pending Inbox must be claimed by the newly-created parent ChatRun in its create transaction");
        assertTrue(terminalService.terminalize(new ChatRunTerminalService.TerminalRequest(
                firstRunId, List.of("accepted"), "succeeded", "success", null, null,
                0, 0, ChatRunTerminalService.TerminalSource.STREAM, List.of())).committed());
        String laterRunId = UUID.randomUUID().toString();
        submit(laterRunId, fixture.session(), fixture.user(), fixture.workspace(),
                "later parent run", fixture.principal().getId().toString());
        assertEquals(firstRunId, claimedRunId(fixture.inboxId()),
                "a terminal/dispatch-failed claim is durable and never automatically transferred");
    }

    @Test
    void parentCreateRollbackLeavesPendingInboxUnclaimed() throws Exception {
        PendingInboxFixture fixture = createPendingInboxFixture("claim-rollback");
        String runId = UUID.randomUUID().toString();
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.executeWithoutResult(status -> {
            submit(runId, fixture.session(), fixture.user(), fixture.workspace(),
                    "rollback parent create", fixture.principal().getId().toString());
            assertEquals(runId, claimedRunId(fixture.inboxId()),
                    "the claim is visible inside the parent create transaction before rollback");
            status.setRollbackOnly();
        });
        assertTrue(chatRunRepository.findById(UUID.fromString(runId)).isEmpty(),
                "the parent ChatRun creation must roll back");
        assertNull(claimedRunId(fixture.inboxId()), "the Inbox claim must roll back with the parent Run");
    }

    @Test
    void disabledPrincipalIsRefusedByExplicitResponderAuthorization() {
        ChatFixture fixture = createChatFixture("v15-second-submission");
        saveBoundSession(fixture.session(), fixture.principal());
        fixture.principal().setDisabledAt(java.time.Instant.now());
        agentPrincipalRepository.saveAndFlush(fixture.principal());
        UUID participantId = sessionParticipantRepository.findFirstBySessionIdAndPrincipalId(
                        fixture.session().getId(), fixture.principal().getId())
                .orElseThrow()
                .getId();
        CpApiException error = assertThrows(CpApiException.class,
                () -> sessionParticipantService.authorizeAsParticipant(
                        fixture.user().getId().toString(), fixture.workspace().getId().toString(),
                        fixture.session().getId().toString(), participantId.toString()));
        assertEquals(HttpStatus.FORBIDDEN, error.getStatus());
        assertEquals("PARTICIPANT_DISABLED", error.getCode());
        assertTrue(chatRunRepository.findBySessionIdOrderByCreatedAtDescIdDesc(
                        fixture.session().getId().toString(), org.springframework.data.domain.PageRequest.of(0, 10))
                .isEmpty(),
                "authorization refuses the disabled responder before any Run is created");
    }

    @Test
    void persistsToolOnlyTurnWithV2SnapshotAndProjectsItAfterRefresh() {
        ChatFixture fixture = createChatFixture("tool-snapshot");
        saveBoundSession(fixture.session(), fixture.principal());
        String runId = UUID.randomUUID().toString();
        ChatSubmissionService.Submission submission = submit(runId, fixture.session(), fixture.user(),
                fixture.workspace(), "prompt", fixture.principal().getId().toString());
        String branchId = submission.run().getBranchId();
        String callId = UUID.randomUUID().toString();
        appendToolEvent(fixture, runId, branchId, "tool.called", Map.of(
                "schemaVersion", 2,
                "toolCallId", callId,
                "toolName", "read_file",
                "runId", runId,
                "arguments", Map.of("path", "src/main.rs")));
        appendToolEvent(fixture, runId, branchId, "tool.result", Map.of(
                "schemaVersion", 2,
                "toolCallId", callId,
                "toolName", "read_file",
                "runId", runId,
                "status", "completed",
                "result", "placeholder"));
        String messageId = submissionService.persistAssistantResponse(
                fixture.session().getId().toString(), runId, "", null);
        assertNotNull(messageId);
        Message stored = messageRepository.findById(UUID.fromString(messageId)).orElseThrow();
        assertEquals("", stored.getContent());
        assertNotNull(stored.getToolCalls());
        assertTrue(stored.getToolCalls().contains(callId));
        assertFalse(stored.getToolCalls().contains("request_approval"));
        BranchPathService.BranchVisibility visibility = branchPathService.resolveVisibility(
                fixture.session().getId().toString(), branchId);
        String rootBranchId = branchPathService.resolvePath(fixture.session().getId().toString(), branchId);
        List<Map<String, Object>> messages = messageReadService.listVisibleMessages(
                fixture.session().getId().toString(), fixture.workspace().getId().toString(),
                rootBranchId, visibility);
        Map<String, Object> assistant = messages.stream()
                .filter(message -> messageId.equals(String.valueOf(message.get("id"))))
                .findFirst()
                .orElseThrow();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cards = (List<Map<String, Object>>) assistant.get("toolCalls");
        assertNotNull(cards);
        assertEquals(1, cards.size());
        assertEquals(callId, cards.get(0).get("id"));
        assertEquals("read_file", cards.get(0).get("name"));
        assertEquals("{\"path\":\"src/main.rs\"}", cards.get(0).get("arguments"));
        assertEquals("completed", cards.get(0).get("status"));
        assertNotNull(cards.get(0).get("result"));
    }

    @Test
    void refusalCodeSurvivesTheDurableSanitizerSnapshotAndTheMessageListing() {
        for (String code : List.of(
                ToolRefusalCodes.DELEGATION_LIMIT_EXCEEDED,
                ToolRefusalCodes.SPAWN_ARGUMENTS_INVALID)) {
            assertRefusalCodeSurvivesAllCarriers(code);
        }
    }

    @Test
    void persistsLegacySnapshotAndFiltersApprovalTool() throws Exception {
        ChatFixture fixture = createChatFixture("tool-legacy");
        saveBoundSession(fixture.session(), fixture.principal());
        String runId = UUID.randomUUID().toString();
        ChatSubmissionService.Submission submission = submit(runId, fixture.session(), fixture.user(),
                fixture.workspace(), "prompt", fixture.principal().getId().toString());
        String branchId = submission.run().getBranchId();
        appendToolEvent(fixture, runId, branchId, "tool.called", Map.of(
                "call_id", "approval-call", "tool_name", "request_approval",
                "tool_input", Map.of("action", "approve")));
        appendToolEvent(fixture, runId, branchId, "tool.called", Map.of(
                "call_id", "legacy-call", "tool_name", "execute_command",
                "tool_input", Map.of("command", "cargo test")));
        appendToolEvent(fixture, runId, branchId, "tool.result", Map.of(
                "call_id", "legacy-call", "tool_name", "execute_command",
                "status", "failed", "result", "boom"));
        String messageId = submissionService.persistAssistantResponse(
                fixture.session().getId().toString(), runId, "done", null);
        assertNotNull(messageId);
        Message stored = messageRepository.findById(UUID.fromString(messageId)).orElseThrow();
        assertFalse(stored.getToolCalls().contains("approval-call"));
        assertTrue(stored.getToolCalls().contains("legacy-call"));
        var card = objectMapper.readTree(stored.getToolCalls()).path("calls").get(0);
        assertEquals("legacy-call", card.path("id").asText());
        assertEquals("execute_command", card.path("name").asText());
        assertEquals("failed", card.path("status").asText());
    }

    @Test
    void persistsInterruptedToolOnlyTurnWithRunningCard() throws Exception {
        ChatFixture fixture = createChatFixture("tool-interrupted");
        saveBoundSession(fixture.session(), fixture.principal());
        String runId = UUID.randomUUID().toString();
        ChatSubmissionService.Submission submission = submit(runId, fixture.session(), fixture.user(),
                fixture.workspace(), "prompt", fixture.principal().getId().toString());
        String branchId = submission.run().getBranchId();
        appendToolEvent(fixture, runId, branchId, "tool.called", Map.of(
                "call_id", "interrupted-call", "tool_name", "read_file",
                "tool_input", Map.of("path", "README.md")));
        String messageId = submissionService.persistAssistantResponse(
                fixture.session().getId().toString(), runId, "", null);
        assertNotNull(messageId);
        Message stored = messageRepository.findById(UUID.fromString(messageId)).orElseThrow();
        var card = objectMapper.readTree(stored.getToolCalls()).path("calls").get(0);
        assertEquals("interrupted-call", card.path("id").asText());
        assertEquals("running", card.path("status").asText());
        assertFalse(card.has("completedAt"));
    }

    @Test
    void skipsBlankTurnWithoutTools() {
        ChatFixture fixture = createChatFixture("tool-empty");
        saveBoundSession(fixture.session(), fixture.principal());
        String runId = UUID.randomUUID().toString();
        submit(runId, fixture.session(), fixture.user(), fixture.workspace(),
                "prompt", fixture.principal().getId().toString());
        String messageId = submissionService.persistAssistantResponse(
                fixture.session().getId().toString(), runId, "", null);
        assertNull(messageId);
        assertTrue(messageRepository.findBySessionIdOrderByCreatedAtAsc(
                        fixture.session().getId().toString()).stream()
                .noneMatch(message -> message.getRole() == MessageRole.ASSISTANT));
    }

    @Test
    void persistsReasoningAndReadsItBack() {
        ChatFixture fixture = createChatFixture("reasoning-roundtrip");
        saveBoundSession(fixture.session(), fixture.principal());
        String runId = UUID.randomUUID().toString();
        submit(runId, fixture.session(), fixture.user(), fixture.workspace(),
                "prompt", fixture.principal().getId().toString());
        String reasoning = "thinking about the request\nsecond line";
        String messageId = submissionService.persistAssistantResponse(
                fixture.session().getId().toString(), runId, "final answer", reasoning);
        assertNotNull(messageId);
        Message stored = messageRepository.findById(UUID.fromString(messageId)).orElseThrow();
        assertEquals("final answer", stored.getContent());
        assertEquals(reasoning, stored.getReasoning(),
                "reasoning must survive the write→read round trip verbatim");
        String reasoningOnlyId = submissionService.persistAssistantResponse(
                fixture.session().getId().toString(), runId, "", "only thinking");
        assertNotNull(reasoningOnlyId);
        Message reasoningOnly = messageRepository.findById(UUID.fromString(reasoningOnlyId)).orElseThrow();
        assertEquals("", reasoningOnly.getContent());
        assertEquals("only thinking", reasoningOnly.getReasoning());
        String plainId = submissionService.persistAssistantResponse(
                fixture.session().getId().toString(), runId, "plain", "");
        assertNotNull(plainId);
        Message plain = messageRepository.findById(UUID.fromString(plainId)).orElseThrow();
        assertNull(plain.getReasoning(), "blank reasoning must stay NULL, not become an empty string");
    }

    @Test
    void admissionSnapshotFreezesMemoryAndSkillComponents() {
        ChatFixture fixture = createChatFixture("bl284-285");
        saveBoundSession(fixture.session(), fixture.principal());
        String runId = UUID.randomUUID().toString();
        ChatSubmissionService.Submission submission = submit(runId, fixture.session(), fixture.user(),
                fixture.workspace(), "snapshot guard", fixture.principal().getId().toString());
        var snapshot = submission.run().getContextTemplateSnapshot();
        var components = snapshot.path("template").path("components");
        assertTrue(components.isArray(), "the frozen snapshot must carry a component manifest: " + snapshot);
        java.util.Set<String> types = new java.util.HashSet<>();
        components.forEach(component -> types.add(component.path("type").asText()));
        assertTrue(types.contains("agent_memory"),
                "missing agent_memory — someone reverted BL-284 (1dfab579): the memory component "
                        + "dropped out of the admission snapshot; components=" + types);
        assertTrue(types.contains("skill_catalog"),
                "missing skill_catalog — someone reverted BL-285 (939c8e6b): the skills component "
                        + "dropped out of the admission snapshot; components=" + types);
        ChatRun persisted = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
        assertTrue(persisted.getContextTemplateSnapshot().path("template").path("components")
                        .findValuesAsString("type").containsAll(java.util.List.of("agent_memory", "skill_catalog")),
                "the persisted row is the contract; an in-memory snapshot alone proves nothing");
    }

    @Test
    void delegationRefusesParentSessionWithoutAgentPrincipal() throws Exception {
        User user = userRepository.save(new User("deleg-null-" + UUID.randomUUID() + "@test.com",
                "hash", "Delegation null principal"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Delegation Null Workspace",
                user.getId().toString());
        workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), user.getId().toString(),
                WorkspaceRole.OWNER);
        AgentPrincipal principal = savePrincipal(user);
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principal.getId().toString(),
                workspace.getId().toString(), objectMapper.createArrayNode()));
        Session parent = new Session(workspace.getId().toString(), user.getId().toString(),
                "Null principal parent");
        parent.setId(UUID.randomUUID());
        saveBoundChatSession(parent, user);
        saveBoundSession(parent, principal);
        String parentRunId = UUID.randomUUID().toString();
        chatRunRepository.saveAndFlush(new ChatRun(parentRunId, parent.getId().toString(),
                user.getId().toString(), workspace.getId().toString(), "parent-null-" + parentRunId,
                "parent-hash", "provider", "model", "workspace", "succeeded"));
        String idempotencyKey = "deleg-null-" + UUID.randomUUID();
        String authorizationBody = submissionService.delegationAuthorizationBody("task");
        CpApiException refused = assertThrows(CpApiException.class, () -> submissionService.createDelegation(
                parentRunId, principal.getId().toString(), "task", idempotencyKey,
                new ChatSubmissionService.SpawnAuthorization(authorizationBody, null, null)));
        assertEquals("SPAWN_PARENT_PRINCIPAL_MISSING", refused.getCode());
        assertEquals(HttpStatus.CONFLICT, refused.getStatus());
        assertTrue(chatRunRepository.findAll().stream()
                        .noneMatch(run -> idempotencyKey.equals(run.getIdempotencyKey())),
                "no derived run may be written for a NULL-principal parent");
    }
}
