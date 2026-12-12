package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.MessageRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentHandoffServiceTest {
    private static final UUID CALLER_RUN = UUID.randomUUID();
    private static final UUID SESSION_ID = UUID.randomUUID();
    private static final UUID RESPONDER_PRINCIPAL = UUID.randomUUID();
    private static final UUID CALLER_PARTICIPANT = UUID.randomUUID();
    private static final UUID TARGET = UUID.randomUUID();
    private static final UUID OBSERVER = UUID.randomUUID();
    private static final String KEY = "handoff-key-1";
    private ChatRunRepository chatRunRepository;
    private SessionParticipantRepository participantRepository;
    private MessageRepository messageRepository;
    private ChatSubmissionService submissionService;
    private WakeFanOutService wakeFanOutService;
    private SessionParticipantService participantService;
    private ObjectMapper objectMapper;
    private AgentHandoffService service;
    private ChatRun run;
    @BeforeEach
    void setUp() {
        chatRunRepository = mock(ChatRunRepository.class);
        participantRepository = mock(SessionParticipantRepository.class);
        messageRepository = mock(MessageRepository.class);
        submissionService = mock(ChatSubmissionService.class);
        wakeFanOutService = mock(WakeFanOutService.class);
        participantService = mock(SessionParticipantService.class);
        objectMapper = new ObjectMapper();
        service = new AgentHandoffService(chatRunRepository, participantRepository, messageRepository,
                submissionService, wakeFanOutService, participantService, objectMapper);
        run = mock(ChatRun.class);
        when(run.getSessionId()).thenReturn(SESSION_ID.toString());
        when(run.getWorkspaceId()).thenReturn("ws-1");
        when(run.getUserId()).thenReturn("owner-1");
        when(run.getAgentPrincipalId()).thenReturn(RESPONDER_PRINCIPAL);
        when(run.getStatus()).thenReturn("running");
        when(chatRunRepository.findById(CALLER_RUN)).thenReturn(Optional.of(run));
        SessionParticipant caller = mock(SessionParticipant.class);
        when(caller.getId()).thenReturn(CALLER_PARTICIPANT);
        when(participantRepository.findFirstBySessionIdAndPrincipalId(SESSION_ID, RESPONDER_PRINCIPAL))
                .thenReturn(Optional.of(caller));
    }
    private static WakeFanOutService.TargetedWake dispatched(UUID runId, int targets) {
        return new WakeFanOutService.TargetedWake(List.of(runId), List.of(), List.of(), List.of(),
                List.of(), List.of(), targets);
    }
    private static WakeFanOutService.TargetedWake nothingHappened(int targets, String reason) {
        return new WakeFanOutService.TargetedWake(List.of(),
                List.of(new WakeFanOutService.TargetedFailure(UUID.randomUUID().toString(), reason,
                        "cross_session")),
                List.of(), List.of(), List.of(), List.of(), targets);
    }
    private void stubDelivery(String json) {
        UUID messageId = UUID.randomUUID();
        when(run.getUserMessageId()).thenReturn(messageId.toString());
        Message message = mock(Message.class);
        when(message.getDelivery()).thenReturn(json);
        when(messageRepository.findById(messageId)).thenReturn(Optional.of(message));
    }
    @Test
    void happyPathAnnouncesOnceUnderTheCallingRunAndHandsOffThroughTheAgentRound() {
        UUID childRun = UUID.randomUUID();
        when(wakeFanOutService.agentHandoffFanOut(eq(SESSION_ID), eq("ws-1"), eq("owner-1"),
                eq(CALLER_RUN.toString()), anyString(), eq(List.of(TARGET))))
                .thenReturn(dispatched(childRun, 1));
        when(wakeFanOutService.notifyExplicitObservers(eq(SESSION_ID), eq("ws-1"), eq("owner-1"),
                eq("wake:to:agent:" + CALLER_RUN), eq(List.of(OBSERVER))))
                .thenReturn(List.of(OBSERVER));
        when(submissionService.persistAssistantResponse(eq(SESSION_ID.toString()),
                eq(CALLER_RUN.toString()), eq("交接给你，请接手 T-标记"), any(),
                eq(ChatSubmissionService.AssistantWriteKind.AGENT_HANDOFF)))
                .thenReturn("message-1");
        AgentHandoffService.HandoffOutcome outcome = service.handoff(CALLER_RUN.toString(),
                "交接给你，请接手 T-标记", List.of(TARGET), List.of(OBSERVER), KEY);
        assertEquals("message-1", outcome.messageId());
        assertEquals("wake:to:agent:" + CALLER_RUN, outcome.roundId());
        assertEquals(List.of(OBSERVER), outcome.ccNotified());
        assertEquals(1, outcome.to().runIds().size());
        verify(submissionService).persistAssistantResponse(eq(SESSION_ID.toString()),
                eq(CALLER_RUN.toString()), eq("交接给你，请接手 T-标记"), any(),
                eq(ChatSubmissionService.AssistantWriteKind.AGENT_HANDOFF));
    }
    @Test
    void handoffCarriesTheCallingRunAsTheWakeEdgeParent() {
        when(wakeFanOutService.agentHandoffFanOut(any(), anyString(), anyString(), anyString(),
                anyString(), any())).thenReturn(dispatched(UUID.randomUUID(), 1));
        service.handoff(CALLER_RUN.toString(), "接手吧", List.of(TARGET), List.of(), KEY);
        ArgumentCaptor<String> parent = ArgumentCaptor.forClass(String.class);
        verify(wakeFanOutService).agentHandoffFanOut(eq(SESSION_ID), eq("ws-1"), eq("owner-1"),
                parent.capture(), eq("接手吧"), eq(List.of(TARGET)));
        assertEquals(CALLER_RUN.toString(), parent.getValue(),
                "the agent round is a delegation edge, not a sibling of a user submission");
    }
    private static SessionParticipantService.ParticipantView peer(UUID id, String displayName) {
        return new SessionParticipantService.ParticipantView(id, "AGENT", UUID.randomUUID(), "PRIMARY",
                0, "mention", "respond", List.of(), java.time.Instant.now(), null, displayName, null,
                null, "direct", false, null, null);
    }
    private static SessionParticipantService.ListView rosterOf(
            SessionParticipantService.ParticipantView... views) {
        return new SessionParticipantService.ListView(List.of(views), java.util.Map.of());
    }
    private void stubRoster(SessionParticipantService.ParticipantView... views) {
        when(participantService.list("owner-1", "ws-1", SESSION_ID.toString()))
                .thenReturn(rosterOf(views));
    }
    @Test
    void displayNameTargetResolvesThroughTheSameRosterTheParserUses() {
        stubRoster(peer(TARGET, "ewLead"));
        UUID childRun = UUID.randomUUID();
        when(wakeFanOutService.agentHandoffFanOut(eq(SESSION_ID), eq("ws-1"), eq("owner-1"),
                eq(CALLER_RUN.toString()), anyString(), eq(List.of(TARGET))))
                .thenReturn(dispatched(childRun, 1));
        when(submissionService.persistAssistantResponse(anyString(), anyString(), anyString(), any(),
                any())).thenReturn("message-1");
        AgentHandoffService.HandoffOutcome outcome = service.handoff(CALLER_RUN.toString(),
                "这一步交给你", List.of(), List.of("@ewLead"), List.of(), List.of(), KEY);
        assertEquals(List.of(), outcome.unresolvedNames());
        assertEquals(1, outcome.to().runIds().size());
        verify(wakeFanOutService).agentHandoffFanOut(eq(SESSION_ID), eq("ws-1"), eq("owner-1"),
                eq(CALLER_RUN.toString()), eq("这一步交给你"), eq(List.of(TARGET)));
    }
    @Test
    void unknownDisplayNameRefusesWithTheExistingTokenAndAuditsEveryMiss() {
        stubRoster(peer(TARGET, "ewLead"));
        CpApiException failure = assertThrows(CpApiException.class, () -> service.handoff(
                CALLER_RUN.toString(), "交给幽灵", List.of(), List.of("GhostWriterZ"), List.of(),
                List.of(), KEY));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, failure.getStatus());
        assertEquals("HANDOFF_TARGETS_REQUIRED", failure.getCode());
        org.junit.jupiter.api.Assertions.assertTrue(failure.getMessage().contains("GhostWriterZ"),
                "detail 要点名是哪个名字没解析：" + failure.getMessage());
        org.junit.jupiter.api.Assertions.assertTrue(
                failure.getMessage().contains("mention_unresolved"), "拒绝理由要用既有词：" + failure.getMessage());
        verify(wakeFanOutService).auditUnresolvedTargetName(SESSION_ID, "ws-1", "owner-1",
                "wake:to:agent:" + CALLER_RUN, "to");
        verify(wakeFanOutService, never()).agentHandoffFanOut(any(), anyString(), anyString(),
                anyString(), anyString(), any());
        verify(submissionService, never()).persistAssistantResponse(anyString(), anyString(),
                anyString(), any(), any());
    }
    @Test
    void duplicateDisplayNameIsNotGuessed() {
        stubRoster(peer(TARGET, "ewLead"), peer(OBSERVER, "EWLEAD"));
        CpApiException failure = assertThrows(CpApiException.class, () -> service.handoff(
                CALLER_RUN.toString(), "交给同名的人", List.of(), List.of("ewLead"), List.of(),
                List.of(), KEY));
        assertEquals("HANDOFF_TARGETS_REQUIRED", failure.getCode());
        verify(wakeFanOutService).auditUnresolvedTargetName(eq(SESSION_ID), eq("ws-1"), eq("owner-1"),
                anyString(), eq("to"));
        verify(wakeFanOutService, never()).agentHandoffFanOut(any(), anyString(), anyString(),
                anyString(), anyString(), any());
    }
    @Test
    void partialNameResolutionStillReportsTheUnresolvedOne() {
        stubRoster(peer(TARGET, "ewLead"));
        when(wakeFanOutService.agentHandoffFanOut(any(), anyString(), anyString(), anyString(),
                anyString(), any())).thenReturn(dispatched(UUID.randomUUID(), 1));
        when(submissionService.persistAssistantResponse(anyString(), anyString(), anyString(), any(),
                any())).thenReturn("message-1");
        AgentHandoffService.HandoffOutcome outcome = service.handoff(CALLER_RUN.toString(),
                "一半给人一半给幽灵", List.of(), List.of("ewLead", "GhostWriterZ"), List.of(),
                List.of(), KEY);
        assertEquals(List.of("GhostWriterZ"), outcome.unresolvedNames());
        verify(wakeFanOutService).auditUnresolvedTargetName(eq(SESSION_ID), eq("ws-1"), eq("owner-1"),
                anyString(), eq("to"));
    }
    @Test
    void nothingActedOnAnnouncesNothing() {
        when(wakeFanOutService.agentHandoffFanOut(any(), anyString(), anyString(), anyString(),
                anyString(), any())).thenReturn(nothingHappened(1, "refused"));
        when(wakeFanOutService.notifyExplicitObservers(any(), anyString(), anyString(), anyString(),
                any())).thenReturn(List.of());
        AgentHandoffService.HandoffOutcome outcome = service.handoff(CALLER_RUN.toString(),
                "交接给外人", List.of(TARGET), List.of(OBSERVER), KEY);
        assertNull(outcome.messageId(), "no run, no queue, no notify, no suppression ⇒ no announcement");
        assertEquals(List.of(OBSERVER), outcome.ccIgnored());
        verify(submissionService, never()).persistAssistantResponse(anyString(), anyString(), anyString(),
                any(), any());
    }
    @Test
    void suppressedTargetStillAnnounces() {
        when(wakeFanOutService.agentHandoffFanOut(any(), anyString(), anyString(), anyString(),
                anyString(), any())).thenReturn(new WakeFanOutService.TargetedWake(List.of(), List.of(),
                List.of(), List.of(), List.of(new WakeFanOutService.TargetedFailure(
                TARGET.toString(), "skipped_muted", "respond_policy_muted")), List.of(), 1));
        when(submissionService.persistAssistantResponse(anyString(), anyString(), anyString(), any(),
                any())).thenReturn("message-2");
        assertEquals("message-2", service.handoff(CALLER_RUN.toString(), "交接", List.of(TARGET),
                List.of(), KEY).messageId());
    }
    @Test
    void duplicateObserverOfAToTargetIsNotNotifiedTwice() {
        when(wakeFanOutService.agentHandoffFanOut(any(), anyString(), anyString(), anyString(),
                anyString(), any())).thenReturn(dispatched(UUID.randomUUID(), 1));
        when(wakeFanOutService.notifyExplicitObservers(any(), anyString(), anyString(), anyString(),
                eq(List.of()))).thenReturn(List.of());
        service.handoff(CALLER_RUN.toString(), "交接", List.of(TARGET), List.of(TARGET), KEY);
        verify(wakeFanOutService).notifyExplicitObservers(eq(SESSION_ID), eq("ws-1"), eq("owner-1"),
                eq("wake:to:agent:" + CALLER_RUN), eq(List.of()));
    }
    @Test
    void repeatedTargetsAreCollapsedBeforeDispatch() {
        when(wakeFanOutService.agentHandoffFanOut(any(), anyString(), anyString(), anyString(),
                anyString(), any())).thenReturn(dispatched(UUID.randomUUID(), 1));
        service.handoff(CALLER_RUN.toString(), "交接", List.of(TARGET, TARGET), List.of(), KEY);
        verify(wakeFanOutService).agentHandoffFanOut(eq(SESSION_ID), eq("ws-1"), eq("owner-1"),
                eq(CALLER_RUN.toString()), eq("交接"), eq(List.of(TARGET)));
    }
    @Test
    void missingIdempotencyKeyIsRejectedBeforeAnythingIsRead() {
        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.handoff(CALLER_RUN.toString(), "交接", List.of(TARGET), List.of(), null));
        assertEquals(HttpStatus.BAD_REQUEST, failure.getStatus());
        assertEquals("HANDOFF_IDEMPOTENCY_KEY_REQUIRED", failure.getCode());
        verify(chatRunRepository, never()).findById(any());
    }
    @Test
    void blankContentIsRejected() {
        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.handoff(CALLER_RUN.toString(), "   ", List.of(TARGET), List.of(), KEY));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, failure.getStatus());
        assertEquals("HANDOFF_CONTENT_REQUIRED", failure.getCode());
    }
    @Test
    void emptyAudienceIsRejected() {
        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.handoff(CALLER_RUN.toString(), "交接", List.of(), List.of(), KEY));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, failure.getStatus());
        assertEquals("HANDOFF_TARGETS_REQUIRED", failure.getCode());
    }
    @Test
    void unknownRunIsFourOhFour() {
        when(chatRunRepository.findById(any())).thenReturn(Optional.empty());
        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.handoff(CALLER_RUN.toString(), "交接", List.of(TARGET), List.of(), KEY));
        assertEquals(HttpStatus.NOT_FOUND, failure.getStatus());
        assertEquals("HANDOFF_RUN_NOT_FOUND", failure.getCode());
    }
    @Test
    void terminalRunCannotHandOff() {
        when(run.getStatus()).thenReturn("succeeded");
        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.handoff(CALLER_RUN.toString(), "交接", List.of(TARGET), List.of(), KEY));
        assertEquals(HttpStatus.CONFLICT, failure.getStatus());
        assertEquals("HANDOFF_RUN_NOT_ACTIVE", failure.getCode());
        verify(wakeFanOutService, never()).agentHandoffFanOut(any(), anyString(), anyString(),
                anyString(), anyString(), any());
    }
    @Test
    void unattributedRunCannotHandOff() {
        when(run.getAgentPrincipalId()).thenReturn(null);
        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.handoff(CALLER_RUN.toString(), "交接", List.of(TARGET), List.of(), KEY));
        assertEquals(HttpStatus.CONFLICT, failure.getStatus());
        assertEquals("HANDOFF_RUN_HAS_NO_RESPONDER", failure.getCode());
    }
    @Test
    void selfTargetIsRejected() {
        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.handoff(CALLER_RUN.toString(), "交接给自己", List.of(CALLER_PARTICIPANT),
                        List.of(), KEY));
        assertEquals(HttpStatus.BAD_REQUEST, failure.getStatus());
        assertEquals("PARTICIPANT_SELF_TARGET", failure.getCode());
    }
    @Test
    void selfTargetViaCcIsRejectedToo() {
        CpApiException failure = assertThrows(CpApiException.class,
                () -> service.handoff(CALLER_RUN.toString(), "旁听我自己", List.of(TARGET),
                        List.of(CALLER_PARTICIPANT), KEY));
        assertEquals("PARTICIPANT_SELF_TARGET", failure.getCode());
    }
    @Test
    void provenanceComesFromTheRunRowOnly() {
        when(wakeFanOutService.agentHandoffFanOut(any(), anyString(), anyString(), anyString(),
                anyString(), any())).thenReturn(dispatched(UUID.randomUUID(), 1));
        service.handoff(CALLER_RUN.toString(), "交接", List.of(TARGET), List.of(), KEY);
        verify(run).getAgentPrincipalId();
        verify(run).getSessionId();
        verify(run).getWorkspaceId();
        verify(run).getUserId();
        verify(submissionService).persistAssistantResponse(eq(SESSION_ID.toString()),
                eq(CALLER_RUN.toString()), anyString(), any(),
                eq(ChatSubmissionService.AssistantWriteKind.AGENT_HANDOFF));
        verify(wakeFanOutService, never()).targetedFanOut(any(), anyString(), anyString(), anyString(),
                anyString(), any());
    }
    @Test
    void targetAlreadyInThisSubmissionsToIsReportedAsAlreadyTargetedAndNotDispatchedAgain() {
        stubDelivery("{\"to\":[\"" + TARGET + "\"],\"cc\":[]}");
        when(submissionService.persistAssistantResponse(anyString(), anyString(), anyString(), any(),
                any())).thenReturn("message-already");
        AgentHandoffService.HandoffOutcome outcome = service.handoff(CALLER_RUN.toString(),
                "这件事交给你", List.of(TARGET), List.of(), KEY);
        assertEquals(1, outcome.to().alreadyTargeted().size());
        assertEquals("already_targeted", outcome.to().alreadyTargeted().get(0).reason());
        assertEquals("delivery.to", outcome.to().alreadyTargeted().get(0).detail());
        assertEquals(List.of(), outcome.to().runIds());
        assertEquals(1, outcome.to().accounted(), "the conservation identity still holds");
        verify(wakeFanOutService, never()).agentHandoffFanOut(any(), anyString(), anyString(),
                anyString(), anyString(), any());
    }
    @Test
    void targetOutsideThisSubmissionsToKeepsTheExistingDispatchPath() {
        stubDelivery("{\"to\":[\"" + OBSERVER + "\"],\"cc\":[]}");
        when(wakeFanOutService.agentHandoffFanOut(eq(SESSION_ID), eq("ws-1"), eq("owner-1"),
                eq(CALLER_RUN.toString()), anyString(), eq(List.of(TARGET))))
                .thenReturn(dispatched(UUID.randomUUID(), 1));
        when(submissionService.persistAssistantResponse(anyString(), anyString(), anyString(), any(),
                any())).thenReturn("message-1");
        AgentHandoffService.HandoffOutcome outcome = service.handoff(CALLER_RUN.toString(),
                "这件事交给你", List.of(TARGET), List.of(), KEY);
        assertEquals(1, outcome.to().runIds().size());
        assertEquals(List.of(), outcome.to().alreadyTargeted());
    }
    @Test
    void mixedAudienceDispatchesOnlyTheFreshTargetAndKeepsAccounting() {
        stubDelivery("{\"to\":[\"" + TARGET + "\"],\"cc\":[]}");
        UUID freshChild = UUID.randomUUID();
        when(wakeFanOutService.agentHandoffFanOut(eq(SESSION_ID), eq("ws-1"), eq("owner-1"),
                eq(CALLER_RUN.toString()), anyString(), eq(List.of(OBSERVER))))
                .thenReturn(dispatched(freshChild, 1));
        when(submissionService.persistAssistantResponse(anyString(), anyString(), anyString(), any(),
                any())).thenReturn("message-2");
        AgentHandoffService.HandoffOutcome outcome = service.handoff(CALLER_RUN.toString(),
                "两位都看一下", List.of(TARGET, OBSERVER), List.of(), KEY);
        assertEquals(List.of(freshChild), outcome.to().runIds());
        assertEquals(1, outcome.to().alreadyTargeted().size());
        assertEquals(2, outcome.to().accounted());
    }
    @Test
    void duplicateHopRefusalIsBucketedAsAlreadyTargetedNotFailed() {
        when(wakeFanOutService.agentHandoffFanOut(any(), anyString(), anyString(), anyString(),
                anyString(), any())).thenReturn(new WakeFanOutService.TargetedWake(List.of(),
                List.of(), List.of(), List.of(), List.of(),
                List.of(new WakeFanOutService.TargetedFailure(TARGET.toString(), "chain_refused",
                        "duplicate")), 1));
        when(submissionService.persistAssistantResponse(anyString(), anyString(), anyString(), any(),
                any())).thenReturn("message-3");
        AgentHandoffService.HandoffOutcome outcome = service.handoff(CALLER_RUN.toString(),
                "接手吧", List.of(TARGET), List.of(), KEY);
        assertEquals(1, outcome.to().alreadyTargeted().size());
        assertEquals(List.of(), outcome.to().failedTargets());
        assertEquals(1, outcome.to().accounted());
    }
}
