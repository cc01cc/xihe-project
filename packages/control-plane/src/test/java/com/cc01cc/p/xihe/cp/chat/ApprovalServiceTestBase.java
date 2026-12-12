package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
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
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

abstract class ApprovalServiceTestBase {
    final ChatApprovalRepository approvals = mock(ChatApprovalRepository.class);
    final ChatRunRepository runs = mock(ChatRunRepository.class);
    final ApprovalAgentClient agent = mock(ApprovalAgentClient.class);
    final ApprovalHistoryWriter historyWriter = mock(ApprovalHistoryWriter.class);
    final ApprovalGrantWriter grantWriter = mock(ApprovalGrantWriter.class);
    final AuditLogger audit = mock(AuditLogger.class);
    final PolicyRevision policyRevision = mock(PolicyRevision.class);
    final WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
    final ApprovalPolicySummary policySummary = new ApprovalPolicySummary(
            new PolicyEngine(mock(AuditLogger.class), new BuiltinPolicyContextProvider()));
    final ApprovalPendingStore pendingStore = new ApprovalPendingStore(
            approvals, new ObjectMapper(), policySummary);
    final SessionPolicyState sessionPolicyState = new SessionPolicyState();
    final SessionApprovalMode sessionApprovalMode = mock(SessionApprovalMode.class);
    final AnswererChain answererChain = new AnswererChain(
            List.of(new UserAnswerer(), new AutoReviewAnswerer()));
    final TriggerEventPublisher triggerEvents = mock(TriggerEventPublisher.class);
    final SseEmitterManager sse = mock(SseEmitterManager.class);
    final ChatRunDispatchQueueService dispatchQueue =
            mock(ChatRunDispatchQueueService.class);
    final com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService identity =
            mock(com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService.class);
    final ApprovalService service = new ApprovalService(approvals, runs, agent, new ObjectMapper(),
            historyWriter, grantWriter, audit, policySummary, pendingStore, sessionPolicyState,
            sessionApprovalMode, policyRevision, workspaceRepository, answererChain,
            triggerEvents, sse, dispatchQueue, identity, Runnable::run);
    static final String TEST_RUN_ID = "11111111-1111-1111-1111-111111111111";
    static final String TEST_REQUEST_ID = "22222222-2222-2222-2222-222222222222";
    static final String TEST_USER = "33333333-3333-3333-3333-333333333333";
    static final String TEST_WORKSPACE = "44444444-4444-4444-4444-444444444444";
    static final String TEST_SESSION = "55555555-5555-5555-5555-555555555555";
    static final String POLICY_SNAPSHOT = "{\"effect\":\"ask\",\"sourceLayer\":\"builtin\","
            + "\"matchedRule\":\"{ write, \\\"*\\\", ask }\","
            + "\"reason\":\"requires approval for domain write\",\"mode\":\"manual\","
            + "\"actionClass\":\"write\",\"shape\":\"structured\"}";
    @BeforeEach
    void stubGrantInputs() {
        when(policyRevision.current()).thenReturn(0L);
        stubWorkspaceGeneration(0);
        when(dispatchQueue.claimApproval(any(), any())).thenReturn(true);
        when(identity.instanceId()).thenReturn(java.util.UUID.randomUUID());
    }
    void stubWorkspaceGeneration(int generation) {
        Workspace workspace = new Workspace();
        workspace.setId(UUID.fromString(TEST_WORKSPACE));
        workspace.setGeneration(generation);
        when(workspaceRepository.findById(UUID.fromString(TEST_WORKSPACE)))
                .thenReturn(Optional.of(workspace));
    }
    Map<String, Object> approvalPayload(String sessionId) {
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
    ChatRun runningRun() {
        return new ChatRun(TEST_RUN_ID, TEST_SESSION, TEST_USER, TEST_WORKSPACE,
                "idem-1", "hash", "openai", "model", "workspace", "running");
    }
    ApprovalService serviceWith(ApprovalPolicySummary summary) {
        ApprovalService created = new ApprovalService(approvals, runs, agent, new ObjectMapper(),
                historyWriter, grantWriter, audit, summary,
                new ApprovalPendingStore(approvals, new ObjectMapper(), summary), sessionPolicyState,
                sessionApprovalMode, policyRevision, workspaceRepository, answererChain,
                triggerEvents, sse, dispatchQueue, identity, Runnable::run);
        return created;
    }
    ApprovalService serviceWithAnswerers(ApprovalAnswerer... answerers) {
        ApprovalService created = new ApprovalService(approvals, runs, agent, new ObjectMapper(),
                historyWriter, grantWriter, audit, policySummary, pendingStore, sessionPolicyState,
                sessionApprovalMode, policyRevision, workspaceRepository, new AnswererChain(List.of(answerers)),
                triggerEvents, sse, dispatchQueue, identity, Runnable::run);
        return created;
    }
    ApprovalService serviceWithApplicantUsers(UserRepository users) {
        return new ApprovalService(approvals, runs, agent, new ObjectMapper(),
                historyWriter, grantWriter, audit, policySummary, pendingStore, sessionPolicyState,
                sessionApprovalMode, policyRevision, workspaceRepository, answererChain,
                triggerEvents, sse, dispatchQueue, identity, users, Runnable::run);
    }

    void grant(String tool, String hash, String modeAtGrant, long revision, int generation) {
        sessionPolicyState.addGrant(TEST_SESSION, new SessionPolicyState.Grant(
                hash, tool, modeAtGrant, revision, generation, Instant.now()));
    }

    ChatApproval pending(Instant expiresAt) {
        return approval("pending", expiresAt);
    }
    ChatApproval dispatchUnknown(Instant expiresAt) {
        return approval("dispatch_unknown", expiresAt);
    }
    ChatApproval approval(String state, Instant expiresAt) {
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
}