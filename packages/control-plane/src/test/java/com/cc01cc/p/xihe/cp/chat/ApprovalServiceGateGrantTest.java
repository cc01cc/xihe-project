package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import java.time.Instant;
import java.util.HashMap;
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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApprovalServiceGateGrantTest extends ApprovalServiceTestBase {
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
        verify(agent).respond(TEST_REQUEST_ID, false, "reject", "no answerer is available");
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
        verify(agent).respond(any(), eq(false), eq("reject"), any());
    }
}