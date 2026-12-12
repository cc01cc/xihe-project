package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.MessageRole;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceAgent;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.chat.service.BranchPathService;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.UUID;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class ChatSubmissionAttributionIntegrationTest extends ChatSubmissionServiceIntegrationTestBase {
    @Test
    void humanDelegationChildCarriesProvenanceAndSettlesItsTerminalState() {
        User user = userRepository.save(new User("deleg-" + UUID.randomUUID() + "@test.com", "hash", "Delegator"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Delegation Workspace",
                user.getId().toString());
        workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), user.getId().toString(),
                WorkspaceRole.OWNER);
        AgentPrincipal principal = savePrincipal(user);
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principal.getId().toString(),
                workspace.getId().toString(), objectMapper.createArrayNode()));
        Session parent = new Session(workspace.getId().toString(), user.getId().toString(),
                "Delegation Parent");
        parent.setId(UUID.randomUUID());
        saveBoundChatSession(parent, user);
        saveBoundSession(parent, principal);
        String parentRunId = UUID.randomUUID().toString();
        chatRunRepository.saveAndFlush(parentRun(parentRunId, parent.getId().toString(),
                user.getId().toString(), workspace.getId().toString(), principal));
        String idempotencyKey = "deleg-" + UUID.randomUUID();
        String authorizationBody = submissionService.delegationAuthorizationBody("translate this paragraph");
        ChatSubmissionService.SpawnResult child = submissionService.createDelegation(
                parentRunId, principal.getId().toString(), "translate this paragraph", idempotencyKey,
                new ChatSubmissionService.SpawnAuthorization(authorizationBody, null, null));
        Session childSession = sessionRepository.findById(UUID.fromString(child.sessionId())).orElseThrow();
        assertEquals(Session.KIND_SPAWN, childSession.getKind());
        assertEquals(parent.getId(), childSession.getSpawnedFromSessionId());
        assertEquals(UUID.fromString(parentRunId), childSession.getSpawnedFromRunId());
        assertEquals(principal.getId(),
                sessionParticipantRepository.defaultToPrincipalId(childSession.getId()).orElse(null),
                "the spawn child's conversation identity is its PRIMARY participant");
        assertEquals(1, sessionParticipantRepository.findBySessionIdOrderByOrderIndexAsc(childSession.getId()).size(),
                "the child owns exactly one PRIMARY — the same rule as create/fork/spawn");
        ChatRun childRun = chatRunRepository.findById(UUID.fromString(child.runId())).orElseThrow();
        assertEquals(ChatRun.ORIGIN_SPAWN, childRun.getOrigin());
        assertEquals("accepted", childRun.getStatus());
        assertEquals(parentRunId, childRun.getWaitingOnRunId());
        assertEquals(
                UUID.nameUUIDFromBytes(idempotencyKey.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                UUID.fromString(childRun.getWaitingToolCallId()),
                "the waiting tool-call id is a stable 36-char derivation of the idempotency key");
        assertTrue(terminalService.terminalize(new ChatRunTerminalService.TerminalRequest(
                child.runId(), List.of("accepted"), "succeeded", "success", null, null,
                0, 0, ChatRunTerminalService.TerminalSource.STREAM, List.of())).committed(),
                "the child settles cleanly against the human parent anchor");
        ChatRun settled = chatRunRepository.findById(UUID.fromString(child.runId())).orElseThrow();
        assertEquals("succeeded", settled.getStatus());
        assertNotNull(settled.getTerminalAt());
    }

    @Test
    void delegationReplayOfTheSameKeyReturnsTheExistingChildWithoutSpendingBudgetAgain() {
        User user = userRepository.save(new User("deleg-rp-" + UUID.randomUUID() + "@test.com", "hash", "Delegator"));
        Workspace workspace = workspaceFixture.createOwnedWorkspace("Delegation Replay Workspace",
                user.getId().toString());
        workspaceFixture.bindWorkspaceRole(workspace.getId().toString(), user.getId().toString(),
                WorkspaceRole.OWNER);
        AgentPrincipal principal = savePrincipal(user);
        workspaceAgentRepository.saveAndFlush(new WorkspaceAgent(principal.getId().toString(),
                workspace.getId().toString(), objectMapper.createArrayNode()));
        Session parent = new Session(workspace.getId().toString(), user.getId().toString(),
                "Replay Parent");
        parent.setId(UUID.randomUUID());
        saveBoundChatSession(parent, user);
        saveBoundSession(parent, principal);
        String parentRunId = UUID.randomUUID().toString();
        chatRunRepository.saveAndFlush(parentRun(parentRunId, parent.getId().toString(),
                user.getId().toString(), workspace.getId().toString(), principal));
        String idempotencyKey = "deleg-replay-" + UUID.randomUUID();
        String authorizationBody = submissionService.delegationAuthorizationBody("task");
        ChatSubmissionService.SpawnAuthorization authorization =
                new ChatSubmissionService.SpawnAuthorization(authorizationBody, null, null);
        ChatSubmissionService.SpawnResult first = submissionService.createDelegation(
                parentRunId, principal.getId().toString(), "task", idempotencyKey, authorization);
        ChatSubmissionService.SpawnResult second = submissionService.createDelegation(
                parentRunId, principal.getId().toString(), "task", idempotencyKey, authorization);
        assertEquals(first.sessionId(), second.sessionId(), "same key = same child");
        assertEquals(first.runId(), second.runId());
        assertEquals(1, chatRunRepository.findAll().stream()
                .filter(run -> idempotencyKey.equals(run.getIdempotencyKey())).count(),
                "the replay never inserts a second Run");
    }

    @Test
    void assistantMessageIsAttributedToTheRunsResponderParticipant() {
        ChatFixture fixture = createChatFixture("attribution");
        saveBoundSession(fixture.session(), fixture.principal());
        UUID participantId = sessionParticipantRepository
                .findFirstBySessionIdAndPrincipalId(fixture.session().getId(), fixture.principal().getId())
                .orElseThrow().getId();
        String runId = UUID.randomUUID().toString();
        submit(runId, fixture.session(), fixture.user(), fixture.workspace(), "attribute me",
                fixture.principal().getId().toString());
        ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
        assertEquals(fixture.principal().getId(), run.getAgentPrincipalId(),
                "admission recorded the responder principal (the attribution source of truth)");
        String assistantId = submissionService.persistAssistantResponse(
                fixture.session().getId().toString(), runId, "hello", null);
        assertNotNull(assistantId);
        Message stored = messageRepository.findById(UUID.fromString(assistantId)).orElseThrow();
        assertEquals(participantId, stored.getParticipantId(),
                "assistant Message carries the responder participant (same identity the live SSE badge uses)");
        assertEquals(participantId, sessionParticipantRepository
                        .findFirstBySessionIdAndPrincipalId(fixture.session().getId(),
                                run.getAgentPrincipalId()).orElseThrow().getId(),
                "the invariant is one row: run responder principal ⇔ message participant");
    }

    @Test
    void derivedRunWithoutResponderKeepsNoAttribution() {
        ChatFixture fixture = createChatFixture("attribution-fallback");
        saveBoundSession(fixture.session(), fixture.principal());
        String runId = UUID.randomUUID().toString();
        chatRunRepository.saveAndFlush(new ChatRun(runId, fixture.session().getId().toString(),
                fixture.user().getId().toString(), fixture.workspace().getId().toString(),
                "fallback-key-" + runId, "fallback-hash", "provider", "model", "none", "accepted"));
        String assistantId = submissionService.persistAssistantResponse(
                fixture.session().getId().toString(), runId, "derived run reply", null);
        assertNotNull(assistantId);
        assertNull(messageRepository.findById(UUID.fromString(assistantId)).orElseThrow().getParticipantId(),
                "no run responder ⇒ NULL; A1 removed the Session-column fallback instead of guessing PRIMARY");
    }

    @Test
    void noParticipantRunKeepsAssistantAttributionNull() {
        ChatFixture fixture = createChatFixture("attribution-none");
        sessionRepository.saveAndFlush(fixture.session());
        String runId = UUID.randomUUID().toString();
        ChatSubmissionService.Submission submission = submit(
                runId, fixture.session(), fixture.user(), fixture.workspace(), "no roster row");
        assertNull(submission.run().getAgentPrincipalId(),
                "a Session with no PRIMARY must not acquire an inferred Agent responder");
        assertTrue(chatRunRepository.findById(UUID.fromString(runId)).isPresent());
        String assistantId = submissionService.persistAssistantResponse(
                fixture.session().getId().toString(), runId, "reply without roster", null);
        assertNotNull(assistantId);
        assertNull(messageRepository.findById(UUID.fromString(assistantId)).orElseThrow().getParticipantId(),
                "no participant row ⇒ NULL; the read face then omits the field and the UI renders no badge");
    }

    @Test
    void agentHandoffLineIsAnnouncedWithoutMovingTheRunAssistantPointer() {
        ChatFixture fixture = createChatFixture("handoff-pointer");
        saveBoundSession(fixture.session(), fixture.principal());
        UUID participantId = sessionParticipantRepository
                .findFirstBySessionIdAndPrincipalId(fixture.session().getId(), fixture.principal().getId())
                .orElseThrow().getId();
        String sessionId = fixture.session().getId().toString();
        String runId = UUID.randomUUID().toString();
        submit(runId, fixture.session(), fixture.user(), fixture.workspace(), "handoff host",
                fixture.principal().getId().toString());
        String modelReplyId = submissionService.persistAssistantResponse(sessionId, runId,
                "the real answer", null);
        String handoffId = submissionService.persistAssistantResponse(sessionId, runId,
                "交接给下游继续", null, ChatSubmissionService.AssistantWriteKind.AGENT_HANDOFF);
        assertNotNull(handoffId, "the hand-off line is persisted, not dropped");
        ChatRun run = chatRunRepository.findById(UUID.fromString(runId)).orElseThrow();
        assertEquals(modelReplyId, run.getAssistantMessageId(),
                "AGENT_HANDOFF never moves chat_runs.assistant_message_id");
        Message handoff = messageRepository.findById(UUID.fromString(handoffId)).orElseThrow();
        assertEquals(MessageRole.ASSISTANT, handoff.getRole(),
                "Q3: the audience reads it as the agent speaking in the session");
        assertEquals(runId, handoff.getRunId(), "the line belongs to the CALLING run");
        assertEquals(sessionId, handoff.getSessionId());
        assertEquals(run.getBranchId(), handoff.getBranchId(),
                "branch stamp comes from the same write point (PLAN-0669 one-resolution rule)");
        assertEquals(participantId, handoff.getParticipantId(),
                "durable actor attribution is stamped here too — the write point stays single-source");
        assertNull(handoff.getToolCalls(),
                "the Run tool-call snapshot is not copied onto a second message");
        assertEquals(2, messageRepository.findAll().stream()
                .filter(message -> runId.equals(message.getRunId()))
                .filter(message -> message.getRole() == MessageRole.ASSISTANT).count(),
                "both assistant lines exist side by side: the answer and the announcement");
    }

    @Test
    void agentHandoffLineNeverReentersTheMentionChain() {
        ChatFixture fixture = createChatFixture("handoff-chain");
        saveBoundSession(fixture.session(), fixture.principal());
        String sessionId = fixture.session().getId().toString();
        String runId = UUID.randomUUID().toString();
        submit(runId, fixture.session(), fixture.user(), fixture.workspace(), "chain host",
                fixture.principal().getId().toString());
        submissionService.persistAssistantResponse(sessionId, runId,
                "@Someone model reply", null);
        verify(wakeChainService, times(1)).onAssistantContent(sessionId, runId, "@Someone model reply");
        clearInvocations(wakeChainService);
        submissionService.persistAssistantResponse(sessionId, runId, "@Someone 交接句", null,
                ChatSubmissionService.AssistantWriteKind.AGENT_HANDOFF);
        verify(wakeChainService, never()).onAssistantContent(any(), any(), any());
    }

    @Test
    void unresolvedMentionRidesTheAssistantMessagesOwnDelivery() {
        ChatFixture fixture = createChatFixture("unresolved-delivery");
        saveBoundSession(fixture.session(), fixture.principal());
        String sessionId = fixture.session().getId().toString();
        String runId = UUID.randomUUID().toString();
        submit(runId, fixture.session(), fixture.user(), fixture.workspace(), "host",
                fixture.principal().getId().toString());
        String messageId = submissionService.persistAssistantResponse(sessionId, runId,
                "@ghost 我已经把下一步交给你", null);
        Message row = messageRepository.findById(UUID.fromString(messageId)).orElseThrow();
        assertNotNull(row.getDelivery(), "the miss is projected on the message itself");
        assertTrue(row.getDelivery().contains("unresolved"),
                "same jsonb, existing concept: " + row.getDelivery());
        assertTrue(row.getDelivery().contains("@ghost"),
                "the raw token is kept verbatim (plain text on screen, never an id): "
                        + row.getDelivery());
        assertEquals(Message.VISIBILITY_USER, row.getVisibility());
    }

    @Test
    void cleanAssistantContentLeavesDeliveryAlone() {
        ChatFixture fixture = createChatFixture("unresolved-clean");
        saveBoundSession(fixture.session(), fixture.principal());
        String sessionId = fixture.session().getId().toString();
        String runId = UUID.randomUUID().toString();
        submit(runId, fixture.session(), fixture.user(), fixture.workspace(), "host",
                fixture.principal().getId().toString());
        String messageId = submissionService.persistAssistantResponse(sessionId, runId,
                "没有点名，正常收尾", null);
        assertNull(messageRepository.findById(UUID.fromString(messageId)).orElseThrow().getDelivery(),
                "no unresolved token, no delivery record");
    }

    @Test
    void fencedCodeNamingARealMemberNeitherProjectsNorWakes() {
        ChatFixture fixture = createChatFixture("code-fence-wake");
        saveBoundSession(fixture.session(), fixture.principal());
        String sessionId = fixture.session().getId().toString();
        String runId = UUID.randomUUID().toString();
        submit(runId, fixture.session(), fixture.user(), fixture.workspace(), "host",
                fixture.principal().getId().toString());
        String name = fixture.principal().getName();
        String messageId = submissionService.persistAssistantResponse(sessionId, runId,
                "示例：\n```vue\n<button @" + name + " >go</button>\n```\n以上。", null);
        Message row = messageRepository.findById(UUID.fromString(messageId)).orElseThrow();
        assertNull(row.getDelivery(), "code is not a delivery intent: no unresolved projection");
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM context_events WHERE session_id = ? AND event_type = 'wake_dispatch'",
                Integer.class, UUID.fromString(sessionId)),
                "a roster name inside a fence must not wake anybody");
    }

    @Test
    void messageListingProjectsParticipantIdOnlyWhenAttributed() {
        ChatFixture fixture = createChatFixture("attribution-read");
        saveBoundSession(fixture.session(), fixture.principal());
        UUID participantId = sessionParticipantRepository
                .findFirstBySessionIdAndPrincipalId(fixture.session().getId(), fixture.principal().getId())
                .orElseThrow().getId();
        String runId = UUID.randomUUID().toString();
        submit(runId, fixture.session(), fixture.user(), fixture.workspace(), "read me",
                fixture.principal().getId().toString());
        String assistantId = submissionService.persistAssistantResponse(
                fixture.session().getId().toString(), runId, "reply", null);
        assertNotNull(assistantId);
        String branchId = branchPathService.ensureRootBranchId(fixture.session().getId().toString());
        BranchPathService.BranchVisibility visibility = branchPathService.resolveVisibility(
                fixture.session().getId().toString(), branchId);
        String rootBranchId = branchPathService.resolvePath(fixture.session().getId().toString(), branchId);
        List<Map<String, Object>> messages = messageReadService.listVisibleMessages(
                fixture.session().getId().toString(), fixture.workspace().getId().toString(),
                rootBranchId, visibility);
        Map<String, Object> assistant = messages.stream()
                .filter(message -> assistantId.equals(String.valueOf(message.get("id"))))
                .findFirst().orElseThrow();
        assertEquals(participantId.toString(), String.valueOf(assistant.get("participantId")),
                "assistant rows expose the durable actor to the history DTO");
        Map<String, Object> user = messages.stream()
                .filter(message -> "USER".equals(String.valueOf(message.get("role"))))
                .findFirst().orElseThrow();
        assertFalse(user.containsKey("participantId"),
                "user rows carry no v1 attribution — the field is omitted, not null");
    }

    @Test
    void derivedRunsStampTheSessionBoundPrincipal() {
        ChatFixture main = createChatFixture("stamp-main");
        saveBoundSession(main.session(), main.principal());
        String mainRunId = UUID.randomUUID().toString();
        submit(mainRunId, main.session(), main.user(), main.workspace(), "main",
                main.principal().getId().toString());
        assertEquals(main.principal().getId(),
                chatRunRepository.findById(UUID.fromString(mainRunId)).orElseThrow().getAgentPrincipalId(),
                "main submission stamps the responder");
        ChatFixture followUp = createChatFixture("stamp-follow-up");
        saveBoundSession(followUp.session(), followUp.principal());
        String followUpRunId = UUID.randomUUID().toString();
        submissionService.createFollowUp(followUpRunId, followUp.session().getId().toString(),
                followUp.user().getId().toString(), followUp.workspace().getId().toString(),
                branchPathService.ensureRootBranchId(followUp.session().getId().toString()),
                "follow-up-" + followUpRunId, "hash-follow-up", "provider", "model", "none", null, null,
                "lease", UUID.randomUUID().toString(), "queued prompt", "[]", List.of(),
                sessionParticipantService.participantIdForPrincipal(
                        followUp.session().getId(), followUp.principal().getId())
                        .orElseThrow().toString());
        assertEquals(followUp.principal().getId(),
                chatRunRepository.findById(UUID.fromString(followUpRunId)).orElseThrow().getAgentPrincipalId(),
                "follow-up children are stamped at admission (BL-280)");
        ChatFixture scheduled = createChatFixture("stamp-scheduled");
        saveBoundSession(scheduled.session(), scheduled.principal());
        String scheduledRunId = UUID.randomUUID().toString();
        submissionService.createScheduled(scheduledRunId, scheduled.session().getId().toString(),
                scheduled.user().getId().toString(), scheduled.workspace().getId().toString(),
                branchPathService.ensureRootBranchId(scheduled.session().getId().toString()),
                "scheduled-" + scheduledRunId, "hash-scheduled", "provider", "model", "none", null,
                null, null, UUID.randomUUID().toString(), "wake prompt", "[]", List.of(),
                sessionParticipantService.participantIdForPrincipal(
                        scheduled.session().getId(), scheduled.principal().getId())
                        .orElseThrow().toString());
        assertEquals(scheduled.principal().getId(),
                chatRunRepository.findById(UUID.fromString(scheduledRunId)).orElseThrow().getAgentPrincipalId(),
                "scheduled wake carriers are stamped at admission (BL-280)");
    }

    @Test
    void humanResponderKeepsTheAgentOnlyColumnNull() {
        ChatFixture fixture = createChatFixture("stamp-human");
        saveBoundSession(fixture.session(), fixture.principal());
        SessionParticipant human = sessionParticipantRepository.saveAndFlush(new SessionParticipant(
                fixture.session().getId(), SessionParticipant.KIND_HUMAN, fixture.user().getId(),
                SessionParticipant.ROLE_MEMBER, 20, SessionParticipant.WAKE_MENTION,
                SessionParticipant.RESPOND_WHEN_MENTIONED));
        String runId = UUID.randomUUID().toString();
        submissionService.create(runId, fixture.session().getId().toString(),
                fixture.user().getId().toString(), fixture.workspace().getId().toString(),
                branchPathService.ensureRootBranchId(fixture.session().getId().toString()),
                "human-" + runId, "hash-human", "provider", "model",
                "none", null, null, "lease", UUID.randomUUID().toString(), "hi", "[]", List.of(),
                human.getId().toString());
        assertNull(chatRunRepository.findById(UUID.fromString(runId)).orElseThrow().getAgentPrincipalId(),
                "a HUMAN responder keeps the agent-only column NULL — no stamp, and no FK violation");
    }
}
