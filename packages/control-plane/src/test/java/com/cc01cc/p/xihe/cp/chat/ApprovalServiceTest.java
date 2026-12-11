package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.chat.repository.ChatApprovalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.policy.BuiltinPolicyContextProvider;
import com.cc01cc.p.xihe.cp.policy.PolicyEngine;
import com.cc01cc.p.xihe.cp.policy.PolicyRevision;
import com.cc01cc.p.xihe.cp.policy.SessionApprovalMode;
import com.cc01cc.p.xihe.cp.policy.SessionPolicyState;
import com.cc01cc.p.xihe.cp.event.TriggerEventPublisher;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApprovalServiceTest {

    private final ChatApprovalRepository approvals = mock(ChatApprovalRepository.class);
    private final ChatRunRepository runs = mock(ChatRunRepository.class);
    private final ApprovalAgentClient agent = mock(ApprovalAgentClient.class);
    private final ApprovalHistoryWriter historyWriter = mock(ApprovalHistoryWriter.class);
    private final ApprovalGrantWriter grantWriter = mock(ApprovalGrantWriter.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final PolicyRevision policyRevision = mock(PolicyRevision.class);
    private final WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
    private final ApprovalPolicySummary policySummary = new ApprovalPolicySummary(
            new PolicyEngine(mock(AuditLogger.class), new BuiltinPolicyContextProvider()));
    private final ApprovalPendingStore pendingStore = new ApprovalPendingStore(
            approvals, new ObjectMapper(), policySummary);
    private final SessionPolicyState sessionPolicyState = new SessionPolicyState();
    private final SessionApprovalMode sessionApprovalMode = mock(SessionApprovalMode.class);
    private final AnswererChain answererChain = new AnswererChain(
            List.of(new UserAnswerer(), new AutoReviewAnswerer()));
    private final TriggerEventPublisher triggerEvents = mock(TriggerEventPublisher.class);
    /** PLAN-0676 T3：审批已决广播的出口，只断言"发了一条 approval_decided"。 */
    private final SseEmitterManager sse = mock(SseEmitterManager.class);
    /** task-161：恢复闸替身。默认「拿到槽」（claim 返回 true），park 路径在专门用例里反转。 */
    private final ChatRunDispatchQueueService dispatchQueue =
            mock(ChatRunDispatchQueueService.class);
    private final com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService identity =
            mock(com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService.class);
    private final ApprovalService service = new ApprovalService(approvals, runs, agent, new ObjectMapper(),
            historyWriter, grantWriter, audit, policySummary, pendingStore, sessionPolicyState,
            sessionApprovalMode, policyRevision, workspaceRepository, answererChain,
            triggerEvents, sse, dispatchQueue, identity, Runnable::run);

    private static final String TEST_RUN_ID = "11111111-1111-1111-1111-111111111111";
    private static final String TEST_REQUEST_ID = "22222222-2222-2222-2222-222222222222";
    private static final String TEST_USER = "33333333-3333-3333-3333-333333333333";
    private static final String TEST_WORKSPACE = "44444444-4444-4444-4444-444444444444";
    private static final String TEST_SESSION = "55555555-5555-5555-5555-555555555555";
    private static final String POLICY_SNAPSHOT = "{\"effect\":\"ask\",\"sourceLayer\":\"builtin\","
            + "\"matchedRule\":\"{ write, \\\"*\\\", ask }\","
            + "\"reason\":\"requires approval for domain write\",\"mode\":\"manual\","
            + "\"actionClass\":\"write\",\"shape\":\"structured\"}";

    @BeforeEach
    void stubGrantInputs() {
        when(policyRevision.current()).thenReturn(0L);
        stubWorkspaceGeneration(0);
        // task-161：默认放行恢复槽，既有用例语义不变（decide 照原路执行）。
        when(dispatchQueue.claimApproval(any(), any())).thenReturn(true);
        when(identity.instanceId()).thenReturn(java.util.UUID.randomUUID());
    }

    private void stubWorkspaceGeneration(int generation) {
        Workspace workspace = new Workspace();
        workspace.setId(UUID.fromString(TEST_WORKSPACE));
        workspace.setGeneration(generation);
        when(workspaceRepository.findById(UUID.fromString(TEST_WORKSPACE)))
                .thenReturn(Optional.of(workspace));
    }

    private Map<String, Object> approvalPayload(String sessionId) {
        return Map.of(
                "requestId", TEST_REQUEST_ID,
                "runId", TEST_RUN_ID,
                "sessionId", sessionId,
                "workspaceId", TEST_WORKSPACE,
                "tool", "request_approval",
                "action", "delete file",
                "details", "README.md",
                "expiresAt", Instant.now().plusSeconds(60).toString());
    }

    private ChatRun runningRun() {
        return new ChatRun(TEST_RUN_ID, TEST_SESSION, TEST_USER, TEST_WORKSPACE,
                "idem-1", "hash", "openai", "model", "workspace", "running");
    }

    private ApprovalService serviceWith(ApprovalPolicySummary summary) {
        ApprovalService created = new ApprovalService(approvals, runs, agent, new ObjectMapper(),
                historyWriter, grantWriter, audit, summary,
                new ApprovalPendingStore(approvals, new ObjectMapper(), summary), sessionPolicyState,
                sessionApprovalMode, policyRevision, workspaceRepository, answererChain,
                triggerEvents, sse, dispatchQueue, identity, Runnable::run);
        return created;
    }

    private ApprovalService serviceWithAnswerers(ApprovalAnswerer... answerers) {
        ApprovalService created = new ApprovalService(approvals, runs, agent, new ObjectMapper(),
                historyWriter, grantWriter, audit, policySummary, pendingStore, sessionPolicyState,
                sessionApprovalMode, policyRevision, workspaceRepository, new AnswererChain(List.of(answerers)),
                triggerEvents, sse, dispatchQueue, identity, Runnable::run);
        return created;
    }

    private ApprovalService serviceWithApplicantUsers(UserRepository users) {
        return new ApprovalService(approvals, runs, agent, new ObjectMapper(),
                historyWriter, grantWriter, audit, policySummary, pendingStore, sessionPolicyState,
                sessionApprovalMode, policyRevision, workspaceRepository, answererChain,
                triggerEvents, sse, dispatchQueue, identity, users, Runnable::run);
    }

    @Test
    void recordPendingBindsAgentEventToAuthoritativeRun() {
        ChatRun run = runningRun();
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(run));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.empty());

        service.recordPending(approvalPayload(TEST_SESSION),
                TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE);

        ArgumentCaptor<ChatApproval> captor = ArgumentCaptor.forClass(ChatApproval.class);
        verify(approvals).save(captor.capture());
        assertEquals(TEST_REQUEST_ID, captor.getValue().getRequestId().toString());
        assertEquals("pending", captor.getValue().getState());
        assertEquals(TEST_USER, captor.getValue().getUserId());
        verify(historyWriter).append(eq(UUID.fromString(TEST_REQUEST_ID)), any(), any(),
                eq("requested"), any(), eq("pending"), any(), any(), any(), any());
        ArgumentCaptor<TriggerRecords.EventDraft> event =
                ArgumentCaptor.forClass(TriggerRecords.EventDraft.class);
        verify(triggerEvents).publish(event.capture());
        assertEquals("approval.requested:" + TEST_REQUEST_ID, event.getValue().eventKey());
        assertEquals(TriggerTypes.EventType.APPROVAL_REQUESTED, event.getValue().type());
        assertEquals(TEST_REQUEST_ID, event.getValue().sourceId());
        assertEquals(TEST_USER, event.getValue().actorId());
        assertEquals("delete file", event.getValue().payload().path("actionClass").asText());
    }

    @Test
    void recordPendingBuildsAndSerializesPolicyAtCreationOnly() throws Exception {
        ApprovalPolicySummary summary = mock(ApprovalPolicySummary.class);
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("effect", "ask");
        policy.put("sourceLayer", "builtin");
        policy.put("matchedRule", null);
        policy.put("reason", "requires approval");
        policy.put("mode", "manual");
        policy.put("actionClass", "write");
        policy.put("shape", "structured");
        when(summary.buildAtCreation("write_file", TEST_SESSION, TEST_USER, TEST_WORKSPACE))
                .thenReturn(Optional.of(policy));
        ApprovalService creationService = serviceWith(summary);
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.empty());
        when(approvals.updatePolicySummary(any(), any(), any())).thenReturn(1);
        HashMap<String, Object> payload = new HashMap<>(approvalPayload(TEST_SESSION));
        payload.put("tool", "write_file");
        payload.put("details", "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"secret.md\"}}");

        creationService.recordPending(payload, TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE);

        ArgumentCaptor<ChatApproval> captor = ArgumentCaptor.forClass(ChatApproval.class);
        verify(summary).buildAtCreation("write_file", TEST_SESSION, TEST_USER, TEST_WORKSPACE);
        verify(approvals).save(captor.capture());
        assertEquals(new ObjectMapper().writeValueAsString(policy), captor.getValue().getPolicySummary());
    }

    @Test
    void policySnapshotFailureDoesNotPreventPendingRowPersistence() {
        ApprovalPolicySummary failingSummary = mock(ApprovalPolicySummary.class);
        when(failingSummary.buildAtCreation("write_file", TEST_SESSION, TEST_USER, TEST_WORKSPACE))
                .thenThrow(new IllegalStateException("policy repository unavailable"));
        ApprovalService failureTolerantService = serviceWith(failingSummary);
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.empty());

        Map<String, Object> payload = new HashMap<>(approvalPayload(TEST_SESSION));
        payload.put("tool", "write_file");
        ChatApproval saved = failureTolerantService.recordPending(
                payload, TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE);

        assertNotNull(saved);
        assertNull(saved.getPolicySummary());
        // PLAN-0337 V25：便利重载属 Agent 中继路径，来源必须落成 agent_relay。
        assertEquals(ChatApproval.ORIGIN_AGENT_RELAY, saved.getOrigin());
        verify(approvals).save(any(ChatApproval.class));
    }

    @Test
    void livePayloadCarriesDurableOriginForBothCreationPaths() {
        ChatApproval relayed = pending(Instant.now().plusSeconds(60));
        relayed.setOrigin(ChatApproval.ORIGIN_AGENT_RELAY);
        ChatApproval gated = pending(Instant.now().plusSeconds(60));
        gated.setOrigin(ChatApproval.ORIGIN_CP_GATE);

        // PLAN-0371 (APV-4): the durable provenance must reach the live/replay envelope.
        assertEquals(ChatApproval.ORIGIN_AGENT_RELAY, service.livePayload(relayed).get("origin"));
        assertEquals(ChatApproval.ORIGIN_CP_GATE, service.livePayload(gated).get("origin"));
    }

    @Test
    void livePayloadKeepsNullOriginForLegacyRows() {
        ChatApproval legacy = pending(Instant.now().plusSeconds(60));

        Map<String, Object> payload = service.livePayload(legacy);

        assertTrue(payload.containsKey("origin"));
        assertNull(payload.get("origin"));
    }

    @Test
    void recordPendingRejectsMismatchedRunIdentity() {
        ChatRun run = runningRun();
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(run));

        CpApiException error = assertThrows(CpApiException.class, () -> service.recordPending(
                Map.of(
                        "requestId", TEST_REQUEST_ID,
                        "runId", TEST_RUN_ID,
                        "sessionId", "other-session",
                        "action", "delete file"),
                TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE));

        assertEquals("AGENT_EVENT_ID_MISMATCH", error.getCode());
    }

    @Test
    void decidePersistsApprovedOnlyAfterAgentAccepts() {
        ChatApproval approval = pending(Instant.now().plusSeconds(60));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.markDispatching(eq(UUID.fromString(TEST_REQUEST_ID)), eq(true), any(),
                any(), any(), any(), any(Instant.class)))
                .thenReturn(1);
        when(approvals.markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("approved"), eq("once"), any(Instant.class)))
                .thenReturn(1);
        when(agent.respond(TEST_REQUEST_ID, true, "once", null))
                .thenReturn(Map.of("status", "accepted", "requestId", TEST_REQUEST_ID, "approved", true));

        Map<String, Object> response = service.decide(TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE,
                ApprovalDecision.once());

        assertEquals("accepted", response.get("status"));
        verify(approvals).markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("approved"), eq("once"), any());
        verify(historyWriter).append(eq(UUID.fromString(TEST_REQUEST_ID)), any(), any(),
                eq("decided"), any(), eq("approved"), eq(true), any(), any(), any());
        verify(approvals, never()).saveAndFlush(any());
    }

    /**
     * task-161 / D-1786 面 B：拿不到执行槽 ⇒ 整单决定入队，且**不**执行 respond/markDecided。
     * 这是「决定已作出、等执行」与「决定已执行」的分界：闸在 claim 之后、规则物化之前。
     */
    @Test
    void decideQueuesTheWholeDecisionWhenNoExecutionSlotIsAvailable() {
        ChatApproval approval = pending(Instant.now().plusSeconds(60));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.markDispatching(eq(UUID.fromString(TEST_REQUEST_ID)), eq(true), any(),
                any(), any(), any(), any(Instant.class)))
                .thenReturn(1);
        // 闸拒绝恢复。
        when(dispatchQueue.claimApproval(any(), any())).thenReturn(false);

        Map<String, Object> response = service.decide(TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE,
                ApprovalDecision.once());

        // 响应显式说"排队中"，而不是假装 accepted。
        assertEquals("queued", response.get("status"));
        assertEquals(false, response.containsKey("rule"), "排队时规则尚未物化，不能给出来");
        // 决定没被执行：没有 respond、没有 markDecided、没有广播 —— 这些都留给排水。
        verify(agent, never()).respond(any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any(), any());
        verify(approvals, never()).markDecided(any(), any(), any(), any());
        verify(sse, never()).send(any(), eq("approval_decided"), any());
        // 行保持 dispatching（事实：决定已作出、待执行），可被排水重放。
        verify(dispatchQueue).parkApproval(eq(approval), any(), eq(TEST_USER));
    }

    @Test
    void decideBroadcastsApprovalResolvedToEveryConnectionOfTheSession() {
        // PLAN-0676 T3（BL-333）：A 页决定后必须让同会话的其它页知道"这张卡已处理"，
        // 否则 B 页再点会拿到幂等 200（看起来成功、实际什么都没发生）或 409 冲突。
        ChatApproval approval = pending(Instant.now().plusSeconds(60));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.markDispatching(eq(UUID.fromString(TEST_REQUEST_ID)), eq(true), any(),
                any(), any(), any(), any(Instant.class)))
                .thenReturn(1);
        when(approvals.markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("approved"), eq("once"), any(Instant.class)))
                .thenReturn(1);
        when(agent.respond(TEST_REQUEST_ID, true, "once", null))
                .thenReturn(Map.of("status", "accepted", "requestId", TEST_REQUEST_ID, "approved", true));
        when(sse.send(org.mockito.ArgumentMatchers.anyString(), eq("approval_decided"), any()))
                .thenReturn(true);

        service.decide(TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, ApprovalDecision.once());

        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(sse).send(eq(approval.getSessionId()), eq("approval_decided"), payload.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) payload.getValue();
        assertEquals(TEST_REQUEST_ID, body.get("approvalId"));
        assertEquals("once", body.get("decision"));
        assertEquals(true, body.get("approved"));
        assertEquals(TEST_USER, body.get("decidedBy"));
        assertTrue(body.get("decidedAt") instanceof String);
        // 载荷只带"谁、什么决定、什么时候"：不带工具参数、不带反馈正文（可能含敏感上下文）。
        assertFalse(body.containsKey("arguments"));
        assertFalse(body.containsKey("feedback"));
    }

    @Test
    void decideRelaysToAgentForCpGateApprovalsAndToleratesNotFound() {
        // BL-232 (real-stack finding): a cp_gate row can have an Agent-side waiter (PLAN-0328 T1.9
        // post-gate listener) — the MCP gate answers the first tools/call with a 409 gate frame and
        // the Agent blocks until this push arrives. Without the relay the waiter sleeps until the
        // approval TTL and the run dies with CHAT_EXECUTION_FAILED.
        // A cp_gate row with NO waiter (PLAN-0655 human delegation) answers 404 APPROVAL_NOT_FOUND;
        // that is expected: keep the local decision, never mark dispatch_unknown.
        ChatApproval approval = pending(Instant.now().plusSeconds(60));
        approval.setOrigin(ChatApproval.ORIGIN_CP_GATE);
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.markDispatching(eq(UUID.fromString(TEST_REQUEST_ID)), eq(true), any(),
                any(), any(), any(), any(Instant.class)))
                .thenReturn(1);
        when(approvals.markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("approved"), eq("once"), any(Instant.class)))
                .thenReturn(1);
        when(agent.respond(TEST_REQUEST_ID, true, "once", null))
                .thenThrow(new CpApiException(HttpStatus.NOT_FOUND, "APPROVAL_NOT_FOUND",
                        "no agent-side approval with this id"));

        Map<String, Object> response = service.decide(TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE,
                ApprovalDecision.once());

        assertEquals("accepted", response.get("status"));
        // the relay is attempted for gate rows too (BL-232 restores it)
        verify(agent).respond(TEST_REQUEST_ID, true, "once", null);
        // ...but a missing Agent waiter does not strand the row
        verify(approvals).markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("approved"), eq("once"), any());
        verify(approvals, never()).markDispatchUnknown(any(), any(), any());
    }

    @Test
    void decideKeepsTheDurableDecisionWhenTheAgentRelayFails() {
        // task-2185: the decision commits before the relay; a failed/slow Agent push must never
        // roll the row back to dispatch_unknown (the user already answered).
        ChatApproval approval = pending(Instant.now().plusSeconds(60));
        approval.setOrigin(ChatApproval.ORIGIN_AGENT_RELAY);
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.markDispatching(eq(UUID.fromString(TEST_REQUEST_ID)), eq(true), any(),
                any(), any(), any(), any(Instant.class)))
                .thenReturn(1);
        when(approvals.markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("approved"), eq("once"),
                any(Instant.class))).thenReturn(1);
        when(agent.respond(TEST_REQUEST_ID, true, "once", null))
                .thenThrow(new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_UNAVAILABLE",
                        "agent unreachable"));

        Map<String, Object> response = service.decide(TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE,
                ApprovalDecision.once());

        assertEquals("accepted", response.get("status"));
        assertEquals("approved", approval.getState());
        assertNotNull(approval.getDecidedAt());
        verify(approvals).markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("approved"), eq("once"), any());
        verify(approvals, never()).markDispatchUnknown(any(), any(), any());
        verify(historyWriter).append(eq(UUID.fromString(TEST_REQUEST_ID)), any(), any(),
                eq("decided"), any(), eq("approved"), eq(true), any(), any(), any());
        verify(audit).record(eq(TEST_SESSION), eq("request_approval"), eq("approval_respond_failed"),
                eq("code=AGENT_UNAVAILABLE attempts=3"));
    }

    @Test
    void slowAgentRelayDoesNotDelayTheDurableDecision() throws Exception {
        // task-2185: the user's POST must return with decidedAt committed; a 10s Agent call
        // that is still sleeping cannot hold it open.
        ChatApproval approval = pending(Instant.now().plusSeconds(60));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.markDispatching(eq(UUID.fromString(TEST_REQUEST_ID)), eq(true), any(),
                any(), any(), any(), any(Instant.class))).thenReturn(1);
        when(approvals.markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("approved"), eq("once"),
                any(Instant.class))).thenReturn(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(agent.respond(any(), anyBoolean(), any(), any())).thenAnswer(invocation -> {
            release.await(10, java.util.concurrent.TimeUnit.SECONDS);
            return Map.of("status", "accepted");
        });
        java.util.concurrent.atomic.AtomicReference<Runnable> queued =
                new java.util.concurrent.atomic.AtomicReference<>();
        ApprovalService deferredService = new ApprovalService(approvals, runs, agent, new ObjectMapper(),
                historyWriter, grantWriter, audit, policySummary, pendingStore, sessionPolicyState,
                sessionApprovalMode, policyRevision, workspaceRepository, answererChain,
                triggerEvents, sse, dispatchQueue, identity, queued::set);

        Map<String, Object> response = deferredService.decide(TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE,
                ApprovalDecision.once());

        assertNotNull(approval.getDecidedAt());
        assertTrue(approval.getDecidedAt().isBefore(Instant.now().plusSeconds(1)),
                "decidedAt must be durable before the relay can finish");
        assertEquals("accepted", response.get("status"));
        verify(approvals).markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("approved"), eq("once"), any());
        release.countDown();
        queued.get().run();
        verify(agent).respond(TEST_REQUEST_ID, true, "once", null);
    }

    @Test
    void approvedGateRetryWithTheSameInvocationIsRefusedNotReCarded() {
        // task-2185: after an approval, the same run/tool/arguments retry must not create a
        // second pending row nor park the run again. The unconsumed grant releases the retry.
        when(approvals.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(approvals.findBySessionIdAndToolAndArgumentsHashAndStateInOrderByCreatedAtAsc(
                eq(TEST_SESSION), eq("write_file"), any(), any())).thenReturn(List.of());
        when(approvals.markDispatching(any(), eq(true), any(),
                any(), any(), any(), any(Instant.class))).thenReturn(1);
        when(approvals.markDecided(any(), eq("approved"), eq("once"),
                any(Instant.class))).thenReturn(1);
        when(agent.respond(any(), anyBoolean(), any(), any())).thenReturn(Map.of("status", "accepted"));
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));
        when(runs.transition(any(), any(), any(), any(), any(), any(), anyInt(), anyInt())).thenReturn(1);

        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":7,\"params\":{\"name\":\"write_file\","
                + "\"arguments\":{\"path\":\"README.md\"}}}";
        Optional<ApprovalService.GateApprovalOutcome> first = service.recordGatePending(
                TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE, "write_file", body,
                Instant.now().plusSeconds(300));
        ChatApproval approval = first.orElseThrow().row();
        String firstId = approval.getRequestId().toString();
        when(approvals.findById(approval.getRequestId())).thenReturn(Optional.of(approval));
        service.decide(firstId, TEST_USER, TEST_WORKSPACE, ApprovalDecision.once());
        when(approvals.findBySessionIdAndToolAndArgumentsHashAndStateInOrderByCreatedAtAsc(
                eq(TEST_SESSION), eq("write_file"), any(), any())).thenReturn(List.of());
        String retry = body.replace("\"id\":7", "\"id\":8");
        Optional<ApprovalService.GateApprovalOutcome> second = service.recordGatePending(
                TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE, "write_file", retry,
                Instant.now().plusSeconds(300));

        assertTrue(second.isPresent(), "the dedupe path must answer the retry, not fall back to 409");
        assertEquals(firstId, second.orElseThrow().row().getRequestId().toString(),
                "the retry must reuse the already approved row");
        assertFalse(second.orElseThrow().parked(),
                "an already decided ask must never re-park the run or push a second card");
        verify(approvals, times(1)).save(any());
        verify(runs, times(1)).transition(eq(UUID.fromString(TEST_RUN_ID)), any(), eq("awaiting_approval"),
                any(), any(), any(), anyInt(), anyInt());
    }

    @Test
    void parallelDuplicateGateDeliveriesWithinTheWindowRaiseOnePendingOnly() {
        // task-2185: two identical deliveries arrive before any decision (model retry / two
        // tabs). The second must reuse the first row instead of creating a second pending ask.
        when(approvals.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(approvals.findBySessionIdAndToolAndArgumentsHashAndStateInOrderByCreatedAtAsc(
                eq(TEST_SESSION), eq("write_file"), any(), any())).thenReturn(List.of());
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));
        when(runs.transition(any(), any(), any(), any(), any(), any(), anyInt(), anyInt())).thenReturn(1);
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":7,\"params\":{\"name\":\"write_file\","
                + "\"arguments\":{\"path\":\"README.md\",\"cwd\":null}}}";
        String duplicate = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":8,\"params\":{\"name\":\"write_file\","
                + "\"arguments\":{\"cwd\":\".\",\"path\":\"README.md\"}}}";

        Optional<ApprovalService.GateApprovalOutcome> first = service.recordGatePending(
                TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE, "write_file", body,
                Instant.now().plusSeconds(300));
        ChatApproval row = first.orElseThrow().row();
        when(approvals.findById(row.getRequestId())).thenReturn(Optional.of(row));
        Optional<ApprovalService.GateApprovalOutcome> second = service.recordGatePending(
                TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE, "write_file", duplicate,
                Instant.now().plusSeconds(300));

        assertEquals(row.getRequestId(), second.orElseThrow().row().getRequestId(),
                "the duplicate must reuse the live row");
        verify(approvals, times(1)).save(any());
        // One park for the first ask; the duplicate is suppressed, so no second park/card.
        verify(runs, times(1)).transition(eq(UUID.fromString(TEST_RUN_ID)), any(), eq("awaiting_approval"),
                any(), any(), any(), anyInt(), anyInt());
    }

    @Test
    void decideRejectsExpiredApprovalBeforeCallingAgent() {
        ChatApproval approval = pending(Instant.now().minusSeconds(1));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.markExpired(eq(UUID.fromString(TEST_REQUEST_ID)), any(Instant.class))).thenReturn(1);

        CpApiException error = assertThrows(CpApiException.class,
                () -> service.decide(TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, ApprovalDecision.reject(null)));

        assertEquals(410, error.getStatus().value());
        assertEquals("APPROVAL_EXPIRED", error.getCode());
        verify(approvals).markExpired(eq(UUID.fromString(TEST_REQUEST_ID)), any());
        verify(agent, never()).respond(any(), anyBoolean(), any(), any());
    }

    @Test
    void decideCapturesModeAtGrantInTheAtomicClaim() {
        ChatApproval approval = pending(Instant.now().plusSeconds(60));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.markDispatching(eq(UUID.fromString(TEST_REQUEST_ID)), eq(true), eq("manual"),
                any(), any(), any(), any(Instant.class)))
                .thenReturn(1);
        when(approvals.markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("approved"), eq("once"), any(Instant.class)))
                .thenReturn(1);
        when(agent.respond(TEST_REQUEST_ID, true, "once", null)).thenReturn(Map.of("status", "accepted"));

        Map<String, Object> response = service.decide(TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE,
                ApprovalDecision.once());

        assertEquals("manual", response.get("modeAtGrant"));
        assertEquals("manual", approval.getModeAtGrant());
        verify(approvals).markDispatching(eq(UUID.fromString(TEST_REQUEST_ID)), eq(true),
                eq("manual"), any(), any(), any(), any(Instant.class));
    }

    @Test
    void decideApprovedReturnsTheRunFromAwaitingApprovalOnly() {
        ChatApproval approval = pending(Instant.now().plusSeconds(60));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.markDispatching(eq(UUID.fromString(TEST_REQUEST_ID)), eq(true), any(),
                any(), any(), any(), any(Instant.class)))
                .thenReturn(1);
        when(approvals.markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("approved"), eq("once"), any(Instant.class)))
                .thenReturn(1);
        when(agent.respond(TEST_REQUEST_ID, true, "once", null))
                .thenReturn(Map.of("status", "accepted"));

        Map<String, Object> response = service.decide(TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE,
                ApprovalDecision.once());

        assertEquals("accepted", response.get("status"));
        verify(runs).transition(eq(UUID.fromString(TEST_RUN_ID)), eq(List.of("awaiting_approval")),
                eq("running"), any(), any(), any(), eq(0), eq(0));
    }

    @Test
    void decideRejectedReturnsTheRunFromAwaitingApprovalOnly() {
        ChatApproval approval = pending(Instant.now().plusSeconds(60));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.markDispatching(eq(UUID.fromString(TEST_REQUEST_ID)), eq(false), any(),
                any(), any(), any(), any(Instant.class)))
                .thenReturn(1);
        when(approvals.markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("rejected"), eq("reject"), any(Instant.class)))
                .thenReturn(1);
        when(agent.respond(TEST_REQUEST_ID, false, "reject", null))
                .thenReturn(Map.of("status", "accepted"));

        Map<String, Object> response = service.decide(TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE,
                ApprovalDecision.reject(null));

        assertEquals("accepted", response.get("status"));
        verify(runs).transition(eq(UUID.fromString(TEST_RUN_ID)), eq(List.of("awaiting_approval")),
                eq("running"), any(), any(), any(), eq(0), eq(0));
    }

    @Test
    void decideExpiredReturnsTheRunFromAwaitingApprovalOnly() {
        ChatApproval approval = pending(Instant.now().minusSeconds(1));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.markExpired(eq(UUID.fromString(TEST_REQUEST_ID)), any(Instant.class))).thenReturn(1);

        CpApiException error = assertThrows(CpApiException.class,
                () -> service.decide(TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, ApprovalDecision.once()));

        assertEquals("APPROVAL_EXPIRED", error.getCode());
        verify(runs).transition(eq(UUID.fromString(TEST_RUN_ID)), eq(List.of("awaiting_approval")),
                eq("running"), any(), any(), any(), eq(0), eq(0));
    }

    @Test
    void replayIsScopedToTheAuthorizedSessionAndWorkspace() {
        ChatApproval approval = pending(Instant.now().plusSeconds(60));
        when(approvals.findBySessionIdAndUserIdAndWorkspaceIdAndStateInOrderByCreatedAtAsc(TEST_SESSION, TEST_USER, TEST_WORKSPACE, List.of("pending", "dispatching", "dispatch_unknown")))
                .thenReturn(List.of(approval));

        List<Map<String, Object>> replay = service.replayPending(TEST_SESSION, TEST_USER, TEST_WORKSPACE);

        assertEquals(1, replay.size());
        assertEquals(TEST_REQUEST_ID, replay.get(0).get("requestId").toString());
        assertEquals(true, replay.get(0).get("replayed"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void replayProjectsTheApplicantDisplayNameBesideThePrincipalId() {
        UserRepository users = mock(UserRepository.class);
        User applicant = new User();
        applicant.setId(UUID.fromString(TEST_USER));
        applicant.setUsername("ada");
        applicant.setName("Ada Lovelace");
        when(users.findById(UUID.fromString(TEST_USER))).thenReturn(Optional.of(applicant));
        when(approvals.findBySessionIdAndUserIdAndWorkspaceIdAndStateInOrderByCreatedAtAsc(
                TEST_SESSION, TEST_USER, TEST_WORKSPACE,
                List.of("pending", "dispatching", "dispatch_unknown")))
                .thenReturn(List.of(pending(Instant.now().plusSeconds(60))));

        Map<String, Object> payload = serviceWithApplicantUsers(users)
                .replayPending(TEST_SESSION, TEST_USER, TEST_WORKSPACE).get(0);
        Map<String, Object> applicantView = (Map<String, Object>) payload.get("applicant");

        assertEquals(TEST_USER, applicantView.get("principalId"));
        assertEquals("ada", applicantView.get("displayName"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void replayKeepsTheApplicantPrincipalIdWhenTheReadableNameIsGone() {
        UserRepository users = mock(UserRepository.class);
        when(users.findById(UUID.fromString(TEST_USER))).thenReturn(Optional.empty());
        when(approvals.findBySessionIdAndUserIdAndWorkspaceIdAndStateInOrderByCreatedAtAsc(
                TEST_SESSION, TEST_USER, TEST_WORKSPACE,
                List.of("pending", "dispatching", "dispatch_unknown")))
                .thenReturn(List.of(pending(Instant.now().plusSeconds(60))));

        Map<String, Object> payload = serviceWithApplicantUsers(users)
                .replayPending(TEST_SESSION, TEST_USER, TEST_WORKSPACE).get(0);
        Map<String, Object> applicantView = (Map<String, Object>) payload.get("applicant");

        assertEquals(TEST_USER, applicantView.get("principalId"));
        assertNull(applicantView.get("displayName"));
    }

    @Test
    void replayIncludesUnexpiredDispatchUnknownAndPreservesCanonicalState() {
        Instant expiresAt = Instant.now().plusSeconds(60);
        ChatApproval approval = dispatchUnknown(expiresAt);
        when(approvals.findBySessionIdAndUserIdAndWorkspaceIdAndStateInOrderByCreatedAtAsc(
                TEST_SESSION, TEST_USER, TEST_WORKSPACE,
                List.of("pending", "dispatching", "dispatch_unknown")))
                .thenReturn(List.of(approval));

        Map<String, Object> payload = service.replayPending(TEST_SESSION, TEST_USER, TEST_WORKSPACE).get(0);

        assertEquals("dispatch_unknown", payload.get("state"));
        assertEquals(TEST_RUN_ID, payload.get("runId"));
        assertEquals(TEST_SESSION, payload.get("sessionId"));
        assertEquals(TEST_WORKSPACE, payload.get("workspaceId"));
        assertEquals(expiresAt, payload.get("expiresAt"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void replayWriteFileIncludesDisplayPolicyWithoutArguments() {
        ChatApproval approval = new ChatApproval(
                TEST_REQUEST_ID,
                TEST_RUN_ID,
                TEST_SESSION,
                TEST_USER,
                TEST_WORKSPACE,
                "write_file",
                "Execute write_file",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"secret.md\",\"content\":\"secret\"}}",
                "pending",
                Instant.now().plusSeconds(60));
        approval.setPolicySummary(POLICY_SNAPSHOT);
        approval.setModeAtGrant("manual");
        when(approvals.findBySessionIdAndUserIdAndWorkspaceIdAndStateInOrderByCreatedAtAsc(
                TEST_SESSION, TEST_USER, TEST_WORKSPACE, List.of("pending", "dispatching", "dispatch_unknown")))
                .thenReturn(List.of(approval));

        Map<String, Object> payload = service.replayPending(TEST_SESSION, TEST_USER, TEST_WORKSPACE).get(0);
        Map<String, Object> policy = (Map<String, Object>) payload.get("policy");

        assertEquals("ask", policy.get("effect"));
        assertEquals("builtin", policy.get("sourceLayer"));
        assertEquals("write", policy.get("actionClass"));
        assertEquals("structured", policy.get("shape"));
        assertTrue(policy.get("reason") instanceof String reason && !reason.isBlank());
        assertFalse(policy.containsKey("arguments"));
        assertFalse(policy.containsKey("details"));
        assertFalse(policy.toString().contains("secret.md"));
        assertFalse(policy.toString().contains("secret"));
        assertEquals("manual", policy.get("modeAtGrant"));
    }

    @Test
    void replayKeepsLegacyPayloadWhenPolicyDescriptorFails() {
        ApprovalPolicySummary failingSummary = mock(ApprovalPolicySummary.class);
        when(failingSummary.readStored(null))
                .thenReturn(Optional.empty());
        ApprovalService fallbackService = serviceWith(failingSummary);
        ChatApproval approval = pending(Instant.now().plusSeconds(60));
        when(approvals.findBySessionIdAndUserIdAndWorkspaceIdAndStateInOrderByCreatedAtAsc(
                TEST_SESSION, TEST_USER, TEST_WORKSPACE, List.of("pending", "dispatching", "dispatch_unknown")))
                .thenReturn(List.of(approval));

        Map<String, Object> payload = fallbackService.replayPending(TEST_SESSION, TEST_USER, TEST_WORKSPACE).get(0);

        assertEquals(TEST_REQUEST_ID, payload.get("requestId").toString());
        assertEquals("README.md", payload.get("details"));
        assertFalse(payload.containsKey("policy"));
        verify(failingSummary, never()).buildAtCreation(any(), any(), any(), any());
    }

    @Test
    void consumeApprovedGrantRequiresExactToolAndArguments() {
        ChatApproval approval = new ChatApproval(
                TEST_REQUEST_ID,
                TEST_RUN_ID,
                TEST_SESSION,
                TEST_USER,
                TEST_WORKSPACE,
                "write_file",
                "Execute write_file",
                "{\"tool\":\"write_file\",\"arguments\":{}}",
                "approved",
                Instant.now().plusSeconds(60));
        approval.setApproved(true);
        approval.setPolicyRevision(0L);
        approval.setSandboxGeneration(0);
        approval.setReuseScope("once");
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.consumeApprovedGrant(eq(UUID.fromString(TEST_REQUEST_ID)), eq(TEST_USER),
                eq(TEST_WORKSPACE), eq(TEST_SESSION), eq("write_file"), any(Instant.class))).thenReturn(1);

        boolean consumed = service.consumeApprovedGrant(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, TEST_SESSION, "write_file",
                "{\"jsonrpc\":\"2.0\",\"params\":{\"arguments\":{}},\"id\":1}");

        assertTrue(consumed);
        verify(approvals).consumeApprovedGrant(eq(UUID.fromString(TEST_REQUEST_ID)), eq(TEST_USER),
                eq(TEST_WORKSPACE), eq(TEST_SESSION), eq("write_file"), any(Instant.class));
        // T1.7 R7: the consumption audit shares the consume success boundary.
        verify(audit).record(eq(TEST_SESSION), eq("write_file"), eq("approval_grant_consumed"),
                eq(TEST_REQUEST_ID));
    }

    @Test
    void consumeApprovedGrantRejectsReplayAndMismatchedArguments() {
        ChatApproval approval = new ChatApproval(
                TEST_REQUEST_ID,
                TEST_RUN_ID,
                TEST_SESSION,
                TEST_USER,
                TEST_WORKSPACE,
                "write_file",
                "Execute write_file",
                "{\"tool\":\"write_file\",\"arguments\":{\"path\":\"a\"}}",
                "approved",
                Instant.now().plusSeconds(60));
        approval.setApproved(true);
        approval.setPolicyRevision(0L);
        approval.setSandboxGeneration(0);
        approval.setReuseScope("once");
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));

        assertFalse(service.consumeApprovedGrant(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, TEST_SESSION, "write_file",
                "{\"params\":{\"arguments\":{\"path\":\"b\"}}}"));
        when(approvals.consumeApprovedGrant(eq(UUID.fromString(TEST_REQUEST_ID)), eq(TEST_USER),
                eq(TEST_WORKSPACE), eq(TEST_SESSION), eq("write_file"), any(Instant.class))).thenReturn(0);
        assertFalse(service.consumeApprovedGrant(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, TEST_SESSION, "write_file",
                "{\"params\":{\"arguments\":{\"path\":\"a\"}}}"));
    }

    // PLAN-292 M1 shared cross-language fixture: the expected hash below was
    // produced by the Agent's Python canonical serialization
    // (json.dumps(wrapper, ensure_ascii=False, sort_keys=True, separators=(",", ":")))
    // over the same wrapper {"tool", "arguments"} — see
    // packages/agent/tests/unit/test_approval_tool.py::test_canonical_hash_matches_cp_vector.
    private static final String CANONICAL_VECTOR_ARGUMENTS =
            "{\"path\":\"notes/大文件.md\",\"content\":\"中文内容 line1\\nline2 \\\"quoted\\\"\","
                    + "\"mode\":\"overwrite\",\"size\":1234,\"flag\":true,"
                    + "\"nested\":{\"b\":1,\"a\":[1,2,\"x\"],\"e\":\"\",\"d\":null}}";
    private static final String CANONICAL_VECTOR_HASH =
            "sha256:827e3965b8f623f5722f1ba4f8a29dd38fce8d661b92e386d27502a4fa2a7c27";

    private String vectorMcpBody() {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"params\":{\"name\":\"write_file\",\"arguments\":"
                + CANONICAL_VECTOR_ARGUMENTS + "}}";
    }

    private static String spawnBody(String arguments) {
        return "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":1,\"params\":{\"name\":\"spawn_agent\","
                + "\"arguments\":" + arguments + "}}";
    }

    /** Record a pending spawn gate row exactly as the MCP gate does, then approve it. */
    private ChatApproval recordAndApproveSpawn(String rawArguments) {
        when(approvals.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(approvals.findBySessionIdAndToolAndArgumentsHashAndStateInOrderByCreatedAtAsc(
                eq(TEST_SESSION), eq(ChatSubmissionService.SPAWN_TOOL_NAME), any(), any()))
                .thenReturn(List.of());
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));
        when(runs.transition(any(), any(), any(), any(), any(), any(), anyInt(), anyInt())).thenReturn(1);

        ChatApproval approval = service.recordGatePending(TEST_SESSION, TEST_RUN_ID, TEST_USER,
                TEST_WORKSPACE, ChatSubmissionService.SPAWN_TOOL_NAME, spawnBody(rawArguments),
                Instant.now().plusSeconds(300)).orElseThrow().row();
        approval.setApproved(true);
        approval.setState("approved");
        approval.setDecisionKind("once");
        approval.setReuseScope("once");
        approval.setPolicyRevision(0L);
        approval.setSandboxGeneration(0);
        when(approvals.findById(approval.getRequestId())).thenReturn(Optional.of(approval));
        return approval;
    }

    @Test
    void spawnApprovalConsumesAPromptOnlyApprovalWithTheNormalizedSpawnBody() {
        // The gate freezes the normalized Agent arguments; prompt-only gains its default (fresh)
        // before the hash is stored, so the durable spawn invocation consumes the same body.
        ChatApproval approval = recordAndApproveSpawn("{\"prompt\":\"child task\"}");
        JsonNode frozen = new ObjectMapper().readTree(approval.getDetails()).path("arguments");
        assertEquals("fresh", frozen.path("contextMode").asText(),
                "the approval row must freeze the default before hashing");
        when(approvals.consumeApprovedGrant(eq(approval.getRequestId()), eq(TEST_USER),
                eq(TEST_WORKSPACE), eq(TEST_SESSION), eq(ChatSubmissionService.SPAWN_TOOL_NAME),
                any(Instant.class))).thenReturn(1);

        assertTrue(service.consumeApprovedGrant(approval.getRequestId().toString(), TEST_USER,
                TEST_WORKSPACE, TEST_SESSION, ChatSubmissionService.SPAWN_TOOL_NAME,
                spawnBody("{\"prompt\":\"child task\",\"contextMode\":\"fresh\"}")),
                "prompt-only approval and explicit-default spawn body must share one hash");
    }

    @Test
    void spawnApprovalFreezesAnExplicitContextModeAndConsumesTheOmittedShape() {
        ChatApproval approval = recordAndApproveSpawn(
                "{\"prompt\":\"child task\",\"contextMode\":\"fresh\"}");
        JsonNode frozen = new ObjectMapper().readTree(approval.getDetails()).path("arguments");
        assertEquals("fresh", frozen.path("contextMode").asText());
        when(approvals.consumeApprovedGrant(eq(approval.getRequestId()), eq(TEST_USER),
                eq(TEST_WORKSPACE), eq(TEST_SESSION), eq(ChatSubmissionService.SPAWN_TOOL_NAME),
                any(Instant.class))).thenReturn(1);

        assertTrue(service.consumeApprovedGrant(approval.getRequestId().toString(), TEST_USER,
                TEST_WORKSPACE, TEST_SESSION, ChatSubmissionService.SPAWN_TOOL_NAME,
                spawnBody("{\"prompt\":\"child task\"}")),
                "an explicit-default approval and prompt-only retry must share one hash");
    }

    @Test
    void spawnApprovalRejectsAChangedPromptOrContextMode() {
        ChatApproval approval = recordAndApproveSpawn("{\"prompt\":\"child task\"}");

        assertFalse(service.consumeApprovedGrant(approval.getRequestId().toString(), TEST_USER,
                TEST_WORKSPACE, TEST_SESSION, ChatSubmissionService.SPAWN_TOOL_NAME,
                spawnBody("{\"prompt\":\"a different task\"}")),
                "a changed prompt must stay invalid");
        assertFalse(service.consumeApprovedGrant(approval.getRequestId().toString(), TEST_USER,
                TEST_WORKSPACE, TEST_SESSION, ChatSubmissionService.SPAWN_TOOL_NAME,
                spawnBody("{\"prompt\":\"child task\",\"contextMode\":\"refs\","
                        + "\"contextRefs\":[\"task:11111111-1111-1111-1111-111111111111\"]}")),
                "a changed context mode must stay invalid");
    }

    @Test
    void spawnApprovalCoversRefsAndTargetSessionShapes() {
        String ref = "task:11111111-1111-1111-1111-111111111111";
        ChatApproval refs = recordAndApproveSpawn(
                "{\"prompt\":\"x\",\"contextMode\":\"refs\",\"contextRefs\":[\"" + ref + "\"]}");
        when(approvals.consumeApprovedGrant(eq(refs.getRequestId()), eq(TEST_USER),
                eq(TEST_WORKSPACE), eq(TEST_SESSION), eq(ChatSubmissionService.SPAWN_TOOL_NAME),
                any(Instant.class))).thenReturn(1);
        assertTrue(service.consumeApprovedGrant(refs.getRequestId().toString(), TEST_USER,
                TEST_WORKSPACE, TEST_SESSION, ChatSubmissionService.SPAWN_TOOL_NAME,
                spawnBody("{\"prompt\":\"x\",\"contextRefs\":[\"" + ref + "\"]"
                        + ",\"contextMode\":\"refs\"}")),
                "refs mode must consume regardless of key order");

        String target = "22222222-2222-2222-2222-222222222222";
        ChatApproval targetApproval = recordAndApproveSpawn(
                "{\"prompt\":\"continue\",\"targetSessionId\":\"" + target + "\"}");
        when(approvals.consumeApprovedGrant(eq(targetApproval.getRequestId()), eq(TEST_USER),
                eq(TEST_WORKSPACE), eq(TEST_SESSION), eq(ChatSubmissionService.SPAWN_TOOL_NAME),
                any(Instant.class))).thenReturn(1);
        assertTrue(service.consumeApprovedGrant(targetApproval.getRequestId().toString(), TEST_USER,
                TEST_WORKSPACE, TEST_SESSION, ChatSubmissionService.SPAWN_TOOL_NAME,
                spawnBody("{\"prompt\":\"continue\",\"targetSessionId\":\"" + target + "\""
                        + ",\"contextMode\":\"continue\"}")),
                "targetSessionId defaults to continue and must consume the normalized grant");
        assertFalse(service.consumeApprovedGrant(targetApproval.getRequestId().toString(), TEST_USER,
                TEST_WORKSPACE, TEST_SESSION, ChatSubmissionService.SPAWN_TOOL_NAME,
                spawnBody("{\"prompt\":\"continue\",\"targetSessionId\":"
                        + "\"33333333-3333-3333-3333-333333333333\",\"contextMode\":\"continue\"}")),
                "a changed target session must stay invalid");
    }

    private ChatApproval approvedRowWithHash(String argumentsHash) {
        ChatApproval approval = new ChatApproval(
                TEST_REQUEST_ID,
                TEST_RUN_ID,
                TEST_SESSION,
                TEST_USER,
                TEST_WORKSPACE,
                "write_file",
                "Execute write_file",
                "x".repeat(500) + "…[truncated]",
                "approved",
                Instant.now().plusSeconds(60),
                argumentsHash);
        approval.setApproved(true);
        approval.setPolicyRevision(0L);
        approval.setSandboxGeneration(0);
        approval.setReuseScope("once");
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        return approval;
    }

    @Test
    void consumeApprovedGrantMatchesByHashWhenPreviewTruncated() {
        approvedRowWithHash(CANONICAL_VECTOR_HASH);
        when(approvals.consumeApprovedGrant(eq(UUID.fromString(TEST_REQUEST_ID)), eq(TEST_USER),
                eq(TEST_WORKSPACE), eq(TEST_SESSION), eq("write_file"), any(Instant.class))).thenReturn(1);

        assertTrue(service.consumeApprovedGrant(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, TEST_SESSION, "write_file", vectorMcpBody()));
    }

    @Test
    void consumeApprovedGrantRejectsHashMismatch() {
        approvedRowWithHash(CANONICAL_VECTOR_HASH);
        String otherArguments = CANONICAL_VECTOR_ARGUMENTS.replace("notes/大文件.md", "notes/其他.md");

        assertFalse(service.consumeApprovedGrant(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, TEST_SESSION, "write_file",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"params\":{\"name\":\"write_file\",\"arguments\":"
                        + otherArguments + "}}"));
    }

    @Test
    void consumeApprovedGrantCrossLanguageCanonicalVector() {
        approvedRowWithHash(CANONICAL_VECTOR_HASH);
        when(approvals.consumeApprovedGrant(eq(UUID.fromString(TEST_REQUEST_ID)), eq(TEST_USER),
                eq(TEST_WORKSPACE), eq(TEST_SESSION), eq("write_file"), any(Instant.class))).thenReturn(1);

        // Key order inside mcpBody differs from the canonical form on purpose:
        // the hash must be computed over the canonicalized structure, not raw bytes.
        assertTrue(service.consumeApprovedGrant(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, TEST_SESSION, "write_file", vectorMcpBody()));
    }

    @Test
    void consumeApprovedGrantAcceptsHashWithoutAlgorithmPrefix() {
        approvedRowWithHash(CANONICAL_VECTOR_HASH.substring("sha256:".length()));
        when(approvals.consumeApprovedGrant(eq(UUID.fromString(TEST_REQUEST_ID)), eq(TEST_USER),
                eq(TEST_WORKSPACE), eq(TEST_SESSION), eq("write_file"), any(Instant.class))).thenReturn(1);

        assertTrue(service.consumeApprovedGrant(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, TEST_SESSION, "write_file", vectorMcpBody()));
    }

    private ChatApproval approvedRow(String argumentsHash, Instant expiresAt) {
        ChatApproval approval = new ChatApproval(
                TEST_REQUEST_ID,
                TEST_RUN_ID,
                TEST_SESSION,
                TEST_USER,
                TEST_WORKSPACE,
                "write_file",
                "Execute write_file",
                "{\"tool\":\"write_file\",\"arguments\":{}}",
                "approved",
                expiresAt,
                argumentsHash);
        approval.setApproved(true);
        approval.setPolicyRevision(0L);
        approval.setSandboxGeneration(0);
        approval.setReuseScope("once");
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        return approval;
    }

    @Test
    void consumeRejectsExpiredGrantBeforeTheAtomicUpdate() {
        approvedRow(CANONICAL_VECTOR_HASH, Instant.now().minusSeconds(1));

        assertFalse(service.consumeApprovedGrant(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, TEST_SESSION, "write_file", vectorMcpBody()));

        verify(approvals, never()).consumeApprovedGrant(any(), any(), any(), any(), any(), any());
        verify(audit, never()).record(any(), any(), eq("approval_grant_consumed"), any());
    }

    @Test
    void consumeRejectsLegacyRowsWithoutRevisionOrGeneration() {
        ChatApproval approval = approvedRow(CANONICAL_VECTOR_HASH, Instant.now().plusSeconds(60));
        approval.setPolicyRevision(null);

        assertFalse(service.consumeApprovedGrant(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, TEST_SESSION, "write_file", vectorMcpBody()));

        approval.setPolicyRevision(0L);
        approval.setSandboxGeneration(null);
        assertFalse(service.consumeApprovedGrant(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, TEST_SESSION, "write_file", vectorMcpBody()));

        verify(approvals, never()).consumeApprovedGrant(any(), any(), any(), any(), any(), any());
    }

    @Test
    void consumeRejectsPolicyRevisionMismatch() {
        approvedRow(CANONICAL_VECTOR_HASH, Instant.now().plusSeconds(60));
        when(policyRevision.current()).thenReturn(9L);

        assertFalse(service.consumeApprovedGrant(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, TEST_SESSION, "write_file", vectorMcpBody()));

        verify(approvals, never()).consumeApprovedGrant(any(), any(), any(), any(), any(), any());
    }

    @Test
    void consumeRejectsSandboxGenerationMismatch() {
        approvedRow(CANONICAL_VECTOR_HASH, Instant.now().plusSeconds(60));
        stubWorkspaceGeneration(5);

        assertFalse(service.consumeApprovedGrant(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, TEST_SESSION, "write_file", vectorMcpBody()));

        verify(approvals, never()).consumeApprovedGrant(any(), any(), any(), any(), any(), any());
    }

    @Test
    void consumeRejectsModeRankDowngrade() {
        ChatApproval approval = approvedRow(CANONICAL_VECTOR_HASH, Instant.now().plusSeconds(60));
        approval.setModeAtGrant("auto");
        when(sessionApprovalMode.modeOf(TEST_SESSION)).thenReturn(Optional.of("manual"));

        assertFalse(service.consumeApprovedGrant(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, TEST_SESSION, "write_file", vectorMcpBody()));

        verify(approvals, never()).consumeApprovedGrant(any(), any(), any(), any(), any(), any());
    }

    @Test
    void consumeAllowsAModeRelaxationAfterTheGrant() {
        ChatApproval approval = approvedRow(CANONICAL_VECTOR_HASH, Instant.now().plusSeconds(60));
        approval.setModeAtGrant("manual");
        when(sessionApprovalMode.modeOf(TEST_SESSION)).thenReturn(Optional.of("auto"));
        when(approvals.consumeApprovedGrant(eq(UUID.fromString(TEST_REQUEST_ID)), eq(TEST_USER),
                eq(TEST_WORKSPACE), eq(TEST_SESSION), eq("write_file"), any(Instant.class))).thenReturn(1);

        assertTrue(service.consumeApprovedGrant(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, TEST_SESSION, "write_file", vectorMcpBody()));
    }

    private void grant(String tool, String hash, String modeAtGrant, long revision, int generation) {
        sessionPolicyState.addGrant(TEST_SESSION, new SessionPolicyState.Grant(
                hash, tool, modeAtGrant, revision, generation, Instant.now()));
    }

    @Test
    void sessionGrantReuseHitsForTheExactInvocationAndAudits() {
        grant("write_file", CANONICAL_VECTOR_HASH, "manual", 0L, 0);

        assertTrue(service.tryReuseSessionGrant(
                TEST_SESSION, TEST_WORKSPACE, "write_file", vectorMcpBody()));
        verify(audit).record(eq(TEST_SESSION), eq("write_file"), eq("grant_reused"), eq("scope=session"));
    }

    @Test
    void sessionGrantReuseMissesForAnotherToolOrArguments() {
        grant("write_file", CANONICAL_VECTOR_HASH, "manual", 0L, 0);

        assertFalse(service.tryReuseSessionGrant(
                TEST_SESSION, TEST_WORKSPACE, "edit_file", vectorMcpBody()));
        assertFalse(service.tryReuseSessionGrant(TEST_SESSION, TEST_WORKSPACE, "write_file",
                "{\"params\":{\"arguments\":{\"path\":\"other.md\"}}}"));

        verify(audit, never()).record(any(), any(), eq("grant_reused"), any());
    }

    @Test
    void sessionGrantReuseIsInvalidatedByRevisionGenerationAndMode() {
        grant("write_file", CANONICAL_VECTOR_HASH, "manual", 5L, 0);
        assertFalse(service.tryReuseSessionGrant(
                TEST_SESSION, TEST_WORKSPACE, "write_file", vectorMcpBody()));

        sessionPolicyState.clear(TEST_SESSION);
        grant("write_file", CANONICAL_VECTOR_HASH, "manual", 0L, 5);
        assertFalse(service.tryReuseSessionGrant(
                TEST_SESSION, TEST_WORKSPACE, "write_file", vectorMcpBody()));

        sessionPolicyState.clear(TEST_SESSION);
        grant("write_file", CANONICAL_VECTOR_HASH, "auto", 0L, 0);
        when(sessionApprovalMode.modeOf(TEST_SESSION)).thenReturn(Optional.of("manual"));
        assertFalse(service.tryReuseSessionGrant(
                TEST_SESSION, TEST_WORKSPACE, "write_file", vectorMcpBody()));

        verify(audit, never()).record(any(), any(), eq("grant_reused"), any());
    }

    @Test
    void gateLookupReturnsTheLiveRowAndSkipsCreation() {
        ChatApproval live = pending(Instant.now().plusSeconds(60));
        when(approvals.findBySessionIdAndToolAndArgumentsHashAndStateInOrderByCreatedAtAsc(
                TEST_SESSION, "write_file", CANONICAL_VECTOR_HASH,
                List.of("pending", "dispatching", "dispatch_unknown"))).thenReturn(List.of(live));

        Optional<ChatApproval> found = service.findLivePendingForInvocation(
                TEST_SESSION, "write_file", CANONICAL_VECTOR_HASH);
        Optional<ApprovalService.GateApprovalOutcome> gateRow = service.recordGatePending(
                TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE, "write_file", vectorMcpBody(),
                Instant.now().plusSeconds(300));

        assertSame(live, found.orElse(null));
        assertSame(live, gateRow.orElseThrow().row());
        assertTrue(gateRow.orElseThrow().parked());
        verify(approvals, never()).save(any());
        verify(runs).transition(eq(UUID.fromString(TEST_RUN_ID)), any(), eq("awaiting_approval"),
                any(), any(), any(), eq(0), eq(0));
    }

    @Test
    void gateCreatesThePendingRowWithTheCanonicalFingerprintWhenNoneIsLive() {
        when(approvals.findBySessionIdAndToolAndArgumentsHashAndStateInOrderByCreatedAtAsc(
                TEST_SESSION, "write_file", CANONICAL_VECTOR_HASH,
                List.of("pending", "dispatching", "dispatch_unknown"))).thenReturn(List.of());
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));

        Optional<ApprovalService.GateApprovalOutcome> outcome = service.recordGatePending(
                TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE, "write_file", vectorMcpBody(),
                Instant.now().plusSeconds(300));

        ArgumentCaptor<ChatApproval> captor = ArgumentCaptor.forClass(ChatApproval.class);
        verify(approvals).save(captor.capture());
        assertTrue(outcome.isPresent());
        assertTrue(outcome.orElseThrow().parked());
        assertEquals(CANONICAL_VECTOR_HASH, captor.getValue().getArgumentsHash());
        assertEquals("写入文件", captor.getValue().getAction());
        assertEquals("pending", captor.getValue().getState());
        assertEquals(TEST_RUN_ID, captor.getValue().getRunId());
    }

    @Test
    void recordPendingStoresAgentArgumentsHash() {
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.empty());
        HashMap<String, Object> payload = new HashMap<>(approvalPayload(TEST_SESSION));
        payload.put("argumentsHash", CANONICAL_VECTOR_HASH);

        service.recordPending(payload, TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE);

        ArgumentCaptor<ChatApproval> captor = ArgumentCaptor.forClass(ChatApproval.class);
        verify(approvals).save(captor.capture());
        assertEquals(CANONICAL_VECTOR_HASH, captor.getValue().getArgumentsHash());
    }

    @Test
    void decideReturns400ForMalformedRequestId() {
        CpApiException error = assertThrows(CpApiException.class,
                () -> service.decide("not-a-uuid", TEST_USER, TEST_WORKSPACE, ApprovalDecision.once()));

        assertEquals(400, error.getStatus().value());
        assertEquals("INVALID_REQUEST", error.getCode());
        verify(agent, never()).respond(any(), anyBoolean(), any(), any());
    }

    @Test
    void decideRetriesDispatchUnknownViaExplicitUserDecision() {
        ChatApproval approval = new ChatApproval(
                TEST_REQUEST_ID,
                TEST_RUN_ID,
                TEST_SESSION,
                TEST_USER,
                TEST_WORKSPACE,
                "request_approval",
                "delete file",
                "README.md",
                "dispatch_unknown",
                Instant.now().plusSeconds(60));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.markDispatching(eq(UUID.fromString(TEST_REQUEST_ID)), eq(true), any(),
                any(), any(), any(), any(Instant.class)))
                .thenReturn(1);
        when(approvals.markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("approved"), eq("once"), any(Instant.class)))
                .thenReturn(1);
        when(agent.respond(TEST_REQUEST_ID, true, "once", null))
                .thenReturn(Map.of("status", "accepted", "requestId", TEST_REQUEST_ID, "approved", true));

        Map<String, Object> response = service.decide(TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE,
                ApprovalDecision.once());

        assertEquals("accepted", response.get("status"));
        verify(approvals).markDispatching(eq(UUID.fromString(TEST_REQUEST_ID)), eq(true), any(),
                any(), any(), any(), any(Instant.class));
        verify(approvals).markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("approved"), eq("once"), any());
        verify(historyWriter).append(eq(UUID.fromString(TEST_REQUEST_ID)), any(), any(),
                eq("decided"), any(), eq("approved"), eq(true), any(), any(), any());
    }

    @Test
    void decideExpiresStaleDispatchUnknownInsteadOfStuckConflict() {
        ChatApproval approval = new ChatApproval(
                TEST_REQUEST_ID,
                TEST_RUN_ID,
                TEST_SESSION,
                TEST_USER,
                TEST_WORKSPACE,
                "request_approval",
                "delete file",
                "README.md",
                "dispatch_unknown",
                Instant.now().minusSeconds(1));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.markExpired(eq(UUID.fromString(TEST_REQUEST_ID)), any(Instant.class))).thenReturn(1);

        CpApiException error = assertThrows(CpApiException.class,
                () -> service.decide(TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, ApprovalDecision.reject(null)));

        assertEquals(410, error.getStatus().value());
        assertEquals("APPROVAL_EXPIRED", error.getCode());
        verify(agent, never()).respond(any(), anyBoolean(), any(), any());
    }

    @Test
    void recordPendingRejectsDetailsBeyondAgentPreviewBound() {
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));
        HashMap<String, Object> payload = new HashMap<>(approvalPayload(TEST_SESSION));
        payload.put("details", "x".repeat(513));

        CpApiException error = assertThrows(CpApiException.class, () -> service.recordPending(
                payload, TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE));

        assertEquals("AGENT_EVENT_INVALID", error.getCode());
        verify(approvals, never()).save(any());
    }

    @Test
    void recordPendingAcceptsDetailsAtAgentPreviewBound() {
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.empty());
        HashMap<String, Object> payload = new HashMap<>(approvalPayload(TEST_SESSION));
        payload.put("details", "x".repeat(512));

        service.recordPending(payload, TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE);

        verify(approvals).save(any(ChatApproval.class));
    }

    @Test
    void recordPendingApprovalPreviewPreservesOriginalPayloadText() {
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.empty());
        HashMap<String, Object> payload = new HashMap<>(approvalPayload(TEST_SESSION));
        payload.put("details", "Authorization: Bearer abc123tokenvalue");

        service.recordPending(payload, TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE);

        ArgumentCaptor<String> preview = ArgumentCaptor.forClass(String.class);
        verify(historyWriter).append(eq(UUID.fromString(TEST_REQUEST_ID)), any(), any(),
                eq("requested"), any(), eq("pending"), any(), any(), any(), preview.capture());
        assertTrue(preview.getValue().contains("abc123tokenvalue"));
        assertFalse(preview.getValue().contains("***redacted***"));
    }

    private ChatApproval pending(Instant expiresAt) {
        return approval("pending", expiresAt);
    }

    private ChatApproval dispatchUnknown(Instant expiresAt) {
        return approval("dispatch_unknown", expiresAt);
    }

    private ChatApproval approval(String state, Instant expiresAt) {
        return new ChatApproval(
                TEST_REQUEST_ID,
                TEST_RUN_ID,
                TEST_SESSION,
                TEST_USER,
                TEST_WORKSPACE,
                "request_approval",
                "delete file",
                "README.md",
                state,
                expiresAt);
    }

    @Test
    void findActiveForRunReturnsOnlyOwnedNonExpiredReplayables() {
        ChatApproval active = dispatchUnknown(Instant.now().plusSeconds(60));
        ChatApproval expired = dispatchUnknown(Instant.now().minusSeconds(1));
        when(approvals.findByRunIdAndStateIn(TEST_RUN_ID,
                List.of("pending", "dispatching", "dispatch_unknown")))
                .thenReturn(List.of(active, expired));

        List<Map<String, Object>> activeForRun = service.findActiveForRun(TEST_RUN_ID, TEST_USER, TEST_WORKSPACE);

        assertEquals(1, activeForRun.size());
        assertEquals(TEST_REQUEST_ID, activeForRun.get(0).get("requestId").toString());
        assertEquals("dispatch_unknown", activeForRun.get(0).get("state"));
        assertEquals(Boolean.TRUE, activeForRun.get(0).get("replayed"));
    }

    @Test
    void findActiveForRunRejectsForeignUserOrWorkspace() {
        when(approvals.findByRunIdAndStateIn(TEST_RUN_ID,
                List.of("pending", "dispatching", "dispatch_unknown")))
                .thenReturn(List.of(pending(Instant.now().plusSeconds(60))));

        assertTrue(service.findActiveForRun(TEST_RUN_ID, "99999999-9999-9999-9999-999999999999", TEST_WORKSPACE).isEmpty());
        assertTrue(service.findActiveForRun(TEST_RUN_ID, TEST_USER, "99999999-9999-9999-9999-999999999999").isEmpty());
    }

    // T1.9 answerer seam: both creation paths (Agent relay + gate) converge on one chain.

    @Test
    void recordPendingKeepsTheHumanPathAndAuditsTheUserAnswerer() {
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.empty());

        ChatApproval row = service.recordPending(approvalPayload(TEST_SESSION),
                TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE);

        assertEquals("pending", row.getState());
        assertNull(row.getDecisionKind());
        verify(audit).record(eq(TEST_SESSION), eq("request_approval"), eq("approval_answerer"),
                eq("answerer=user outcome=defer"));
    }

    @Test
    void recordPendingRejectsImmediatelyWhenNoAnswererIsAvailable() {
        ApprovalService noAnswererService = serviceWithAnswerers(new AutoReviewAnswerer());
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.empty());

        ChatApproval row = noAnswererService.recordPending(approvalPayload(TEST_SESSION),
                TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE);

        assertEquals("rejected", row.getState());
        assertEquals("reject", row.getDecisionKind());
        assertEquals(Boolean.FALSE, row.getApproved());
        assertNotNull(row.getDecidedAt());
        ArgumentCaptor<ChatApproval> captor = ArgumentCaptor.forClass(ChatApproval.class);
        verify(approvals).save(captor.capture());
        assertEquals("rejected", captor.getValue().getState());
        verify(audit).record(eq(TEST_SESSION), eq("request_approval"), eq("approval_answerer"),
                eq("answerer=none outcome=unavailable decision=reject"));
        verify(historyWriter).append(eq(UUID.fromString(TEST_REQUEST_ID)), any(), any(),
                eq("decided"), any(), eq("rejected"), eq(false), any(), any(), any());
        // T1.9: the blocked Agent waiter is notified exactly like a user rejection.
        verify(agent).respond(TEST_REQUEST_ID, false, "reject", "no answerer is available");

        // Not actionable: no later decision can turn the terminal row into a live approval.
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(row));
        CpApiException conflict = assertThrows(CpApiException.class, () -> noAnswererService.decide(
                TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE, ApprovalDecision.once()));
        assertEquals("APPROVAL_DECISION_CONFLICT", conflict.getCode());
    }

    @Test
    void recordPendingKeepsTheTerminalRejectWhenTheAnswererNotificationFails() {
        ApprovalService noAnswererService = serviceWithAnswerers(new AutoReviewAnswerer());
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.empty());
        when(agent.respond(TEST_REQUEST_ID, false, "reject", "no answerer is available"))
                .thenThrow(new CpApiException(HttpStatus.BAD_GATEWAY, "AGENT_UNAVAILABLE",
                        "Agent approval service is unavailable"));

        org.slf4j.Logger serviceLogger = org.slf4j.LoggerFactory.getLogger(ApprovalService.class);
        ch.qos.logback.classic.Logger logbackLogger = (ch.qos.logback.classic.Logger) serviceLogger;
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logbackLogger.addAppender(appender);
        ChatApproval row;
        try {
            row = noAnswererService.recordPending(approvalPayload(TEST_SESSION),
                    TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE);
        } finally {
            logbackLogger.detachAppender(appender);
        }

        assertEquals("rejected", row.getState());
        assertEquals("reject", row.getDecisionKind());
        assertEquals(Boolean.FALSE, row.getApproved());
        verify(historyWriter).append(eq(UUID.fromString(TEST_REQUEST_ID)), any(), any(),
                eq("decided"), any(), eq("rejected"), eq(false), any(), any(), any());
        assertTrue(appender.list.stream()
                        .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                        .anyMatch(message -> message.contains("approval_answerer_respond_failed")),
                "a failed notification must be logged, not swallowed");
    }

    @Test
    void recordGatePendingConsultsTheChainAndParksTheRunForTheUser() {
        when(approvals.findBySessionIdAndToolAndArgumentsHashAndStateInOrderByCreatedAtAsc(
                TEST_SESSION, "write_file", CANONICAL_VECTOR_HASH,
                List.of("pending", "dispatching", "dispatch_unknown"))).thenReturn(List.of());
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));

        Optional<ApprovalService.GateApprovalOutcome> outcome = service.recordGatePending(
                TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE, "write_file", vectorMcpBody(),
                Instant.now().plusSeconds(300));

        assertTrue(outcome.orElseThrow().parked());
        assertEquals("pending", outcome.orElseThrow().row().getState());
        // PLAN-0337 V25：闸门创建的 durable 行必须带 cp_gate 来源，才能与 Agent 中继行区分。
        assertEquals(ChatApproval.ORIGIN_CP_GATE, outcome.orElseThrow().row().getOrigin());
        verify(audit).record(eq(TEST_SESSION), eq("write_file"), eq("approval_answerer"),
                eq("answerer=user outcome=defer"));
        verify(runs).transition(eq(UUID.fromString(TEST_RUN_ID)), any(), eq("awaiting_approval"),
                any(), any(), any(), eq(0), eq(0));
    }

    @Test
    void recordGatePendingFailsClosedWithoutParkingTheRunWhenNoAnswererIsAvailable() {
        ApprovalService noAnswererService = serviceWithAnswerers(new AutoReviewAnswerer());
        when(approvals.findBySessionIdAndToolAndArgumentsHashAndStateInOrderByCreatedAtAsc(
                TEST_SESSION, "write_file", CANONICAL_VECTOR_HASH,
                List.of("pending", "dispatching", "dispatch_unknown"))).thenReturn(List.of());
        when(runs.findById(UUID.fromString(TEST_RUN_ID))).thenReturn(Optional.of(runningRun()));

        Optional<ApprovalService.GateApprovalOutcome> outcome = noAnswererService.recordGatePending(
                TEST_SESSION, TEST_RUN_ID, TEST_USER, TEST_WORKSPACE, "write_file", vectorMcpBody(),
                Instant.now().plusSeconds(300));

        assertFalse(outcome.orElseThrow().parked());
        assertEquals("rejected", outcome.orElseThrow().row().getState());
        assertEquals("reject", outcome.orElseThrow().row().getDecisionKind());
        verify(runs, never()).transition(any(), any(), any(), any(), any(), any(), anyInt(), anyInt());
        verify(audit).record(eq(TEST_SESSION), eq("write_file"), eq("approval_answerer"),
                eq("answerer=none outcome=unavailable decision=reject"));
        // T1.9: no card can ever be answered, so the gate reports a terminal rejection instead.
        verify(agent).respond(any(), eq(false), eq("reject"), any());
    }
}
