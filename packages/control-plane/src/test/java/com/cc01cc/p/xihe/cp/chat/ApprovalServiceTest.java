package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatApproval;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import tools.jackson.databind.ObjectMapper;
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

class ApprovalServiceTest extends ApprovalServiceTestBase {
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
        assertEquals(ChatApproval.ORIGIN_AGENT_RELAY, saved.getOrigin());
        verify(approvals).save(any(ChatApproval.class));
    }
    @Test
    void livePayloadCarriesDurableOriginForBothCreationPaths() {
        ChatApproval relayed = pending(Instant.now().plusSeconds(60));
        relayed.setOrigin(ChatApproval.ORIGIN_AGENT_RELAY);
        ChatApproval gated = pending(Instant.now().plusSeconds(60));
        gated.setOrigin(ChatApproval.ORIGIN_CP_GATE);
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
    @Test
    void decideQueuesTheWholeDecisionWhenNoExecutionSlotIsAvailable() {
        ChatApproval approval = pending(Instant.now().plusSeconds(60));
        when(approvals.findById(UUID.fromString(TEST_REQUEST_ID))).thenReturn(Optional.of(approval));
        when(approvals.markDispatching(eq(UUID.fromString(TEST_REQUEST_ID)), eq(true), any(),
                any(), any(), any(), any(Instant.class)))
                .thenReturn(1);
        when(dispatchQueue.claimApproval(any(), any())).thenReturn(false);
        Map<String, Object> response = service.decide(TEST_REQUEST_ID, TEST_USER, TEST_WORKSPACE,
                ApprovalDecision.once());
        assertEquals("queued", response.get("status"));
        assertEquals(false, response.containsKey("rule"), "排队时规则尚未物化，不能给出来");
        verify(agent, never()).respond(any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any(), any());
        verify(approvals, never()).markDecided(any(), any(), any(), any());
        verify(sse, never()).send(any(), eq("approval_decided"), any());
        verify(dispatchQueue).parkApproval(eq(approval), any(), eq(TEST_USER));
    }
    @Test
    void decideBroadcastsApprovalResolvedToEveryConnectionOfTheSession() {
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
        assertFalse(body.containsKey("arguments"));
        assertFalse(body.containsKey("feedback"));
    }
    @Test
    void decideRelaysToAgentForCpGateApprovalsAndToleratesNotFound() {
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
        verify(agent).respond(TEST_REQUEST_ID, true, "once", null);
        verify(approvals).markDecided(eq(UUID.fromString(TEST_REQUEST_ID)), eq("approved"), eq("once"), any());
        verify(approvals, never()).markDispatchUnknown(any(), any(), any());
    }
    @Test
    void decideKeepsTheDurableDecisionWhenTheAgentRelayFails() {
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
}