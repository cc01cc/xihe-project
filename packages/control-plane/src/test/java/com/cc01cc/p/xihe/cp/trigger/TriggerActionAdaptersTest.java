package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import com.cc01cc.p.xihe.cp.chat.ChatTriggerActionAdapter;
import com.cc01cc.p.xihe.cp.chat.SessionWakeupService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.operation.WorkspaceJobStartService;
import com.cc01cc.p.xihe.cp.operation.WorkspaceJobTriggerActionAdapter;
import com.cc01cc.p.xihe.cp.policy.GrantAuthorizationService;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadAccess;
import com.cc01cc.p.xihe.cp.chat.service.SessionReadService;
import com.cc01cc.p.xihe.cp.chat.service.WakeDispatchService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceBackendPolicy;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * task-1708: the three fixed automation adapters reuse the domain command services, re-check the
 * owner's current atoms, and treat the delivery id as the downstream idempotency key.
 */
class TriggerActionAdaptersTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID WORKSPACE = UUID.randomUUID();
    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID SESSION = UUID.randomUUID();
    private static final UUID PARTICIPANT = UUID.randomUUID();
    private static final UUID PRINCIPAL = UUID.randomUUID();
    private static final UUID RUN = UUID.randomUUID();
    private static final UUID JOB = UUID.randomUUID();

    private WakeDispatchService wakeDispatch;
    private SessionWakeupService sessionWakeup;
    private SessionParticipantRepository participants;
    private SessionReadService sessionReads;
    private SessionReadAccess sessionAccess;
    private GrantAuthorizationService grants;
    private TriggerRecipientResolver recipients;
    private ChatRunRepository chatRuns;
    private WorkspaceJobStartService jobs;
    private WorkspaceService workspaces;
    private WorkspaceBackendPolicy backendPolicy;

    private TriggerWakeAgentAction wakeAction;
    private TriggerStartAgentRunAction runAction;
    private TriggerStartWorkspaceJobAction jobAction;
    private ChatTriggerActionAdapter agentActions;
    private WorkspaceJobTriggerActionAdapter jobActions;

    @BeforeEach
    void setUp() {
        wakeDispatch = mock(WakeDispatchService.class);
        sessionWakeup = mock(SessionWakeupService.class);
        participants = mock(SessionParticipantRepository.class);
        sessionReads = mock(SessionReadService.class);
        sessionAccess = mock(SessionReadAccess.class);
        grants = mock(GrantAuthorizationService.class);
        recipients = mock(TriggerRecipientResolver.class);
        chatRuns = mock(ChatRunRepository.class);
        jobs = mock(WorkspaceJobStartService.class);
        workspaces = mock(WorkspaceService.class);
        backendPolicy = mock(WorkspaceBackendPolicy.class);

        agentActions = new ChatTriggerActionAdapter(sessionWakeup, wakeDispatch, participants,
                sessionReads, sessionAccess, grants, chatRuns);
        jobActions = new WorkspaceJobTriggerActionAdapter(jobs, workspaces, backendPolicy, grants);
        wakeAction = new TriggerWakeAgentAction(agentActions, recipients);
        runAction = new TriggerStartAgentRunAction(agentActions, recipients);
        jobAction = new TriggerStartWorkspaceJobAction(jobActions, recipients);

        when(recipients.ownerCanRead(any())).thenReturn(true);
        when(chatRuns.findByUserIdAndSessionIdAndIdempotencyKey(anyString(), anyString(), anyString()))
                .thenReturn(Optional.empty());
    }

    @Test
    void wakeAgentCallsTheExistingDispatcherWithTheDeliveryIdempotencyKey() {
        when(participants.findById(PARTICIPANT)).thenReturn(Optional.of(agentParticipant()));
        when(sessionReads.findById(SESSION)).thenReturn(Optional.of(session()));
        when(grants.allowsUserOnly(any())).thenReturn(true);
        when(wakeDispatch.fire(any(), anyString(), anyString(), anyString(), any(), any(), any(),
                any()))
                .thenReturn(new WakeDispatchService.WakeFireResult(true, RUN, "submitted"));
        TriggerRecords.DeliveryContext context = context(TriggerTypes.EventType.CHAT_RUN_TERMINAL,
                TriggerTypes.ActionKind.WAKE_AGENT, objectNode("participantId", PARTICIPANT.toString()),
                terminalPayload());

        TriggerActionExecutor.ActionOutcome outcome = wakeAction.execute(context);

        assertEquals(TriggerActionExecutor.Outcome.SUCCEEDED, outcome.outcome());
        assertEquals("chat_run:" + RUN, outcome.resultRef());
        ArgumentCaptor<TriggerRecords.Origin> origin =
                ArgumentCaptor.forClass(TriggerRecords.Origin.class);
        verify(wakeDispatch).fire(eq(PARTICIPANT), eq("chain"), eq("automation"),
                eq("automation:" + context.claim().id()), eq(SESSION), isNull(), isNull(),
                origin.capture());
        assertEquals(expectedOrigin(context), origin.getValue());
    }

    @Test
    void wakeAgentReplayReturnsTheOriginalRunWithoutDispatchingAgain() {
        when(participants.findById(PARTICIPANT)).thenReturn(Optional.of(agentParticipant()));
        when(sessionReads.findById(SESSION)).thenReturn(Optional.of(session()));
        when(grants.allowsUserOnly(any())).thenReturn(true);
        TriggerRecords.DeliveryContext context = context(TriggerTypes.EventType.CHAT_RUN_TERMINAL,
                TriggerTypes.ActionKind.WAKE_AGENT, objectNode("participantId", PARTICIPANT.toString()),
                terminalPayload());
        ChatRun existing = mock(ChatRun.class);
        when(existing.getId()).thenReturn(RUN);
        when(chatRuns.findByUserIdAndSessionIdAndIdempotencyKey(
                OWNER.toString(), SESSION.toString(), "automation:" + context.claim().id()))
                .thenReturn(Optional.of(existing));

        TriggerActionExecutor.ActionOutcome outcome = wakeAction.execute(context);

        assertEquals(TriggerActionExecutor.Outcome.SUCCEEDED, outcome.outcome());
        assertEquals("chat_run:" + RUN, outcome.resultRef());
        verifyNoInteractions(wakeDispatch);
    }

    @Test
    void startAgentRunUsesTheExistingWakeupServiceAndItsIdempotencyKey() {
        when(sessionReads.findById(SESSION)).thenReturn(Optional.of(session()));
        when(grants.allowsUserOnly(any())).thenReturn(true);
        when(sessionWakeup.wakeup(anyString(), anyString(), anyString(), anyString(), anyString(),
                isNull(), any()))
                .thenReturn(new SessionWakeupService.WakeupResult(true, RUN));
        TriggerRecords.DeliveryContext context = context(TriggerTypes.EventType.SCHEDULE_DUE,
                TriggerTypes.ActionKind.START_AGENT_RUN,
                objectNode("sessionId", SESSION.toString(), "prompt", "prepare the meeting"),
                schedulePayload());

        TriggerActionExecutor.ActionOutcome outcome = runAction.execute(context);

        assertEquals(TriggerActionExecutor.Outcome.SUCCEEDED, outcome.outcome());
        assertEquals("chat_run:" + RUN, outcome.resultRef());
        ArgumentCaptor<TriggerRecords.Origin> origin =
                ArgumentCaptor.forClass(TriggerRecords.Origin.class);
        verify(sessionWakeup).wakeup(eq(SESSION.toString()), eq(OWNER.toString()),
                eq(WORKSPACE.toString()), eq("prepare the meeting"),
                eq("automation:" + context.claim().id()), isNull(),
                origin.capture());
        assertEquals(expectedOrigin(context), origin.getValue());
    }

    @Test
    void startAgentRunCapacityRefusalIsRetryable() {
        when(sessionReads.findById(SESSION)).thenReturn(Optional.of(session()));
        when(grants.allowsUserOnly(any())).thenReturn(true);
        when(sessionWakeup.wakeup(anyString(), anyString(), anyString(), anyString(), anyString(),
                isNull(), any()))
                .thenReturn(new SessionWakeupService.WakeupResult(false, null));

        TriggerActionExecutor.ActionOutcome outcome = runAction.execute(context(
                TriggerTypes.EventType.SCHEDULE_DUE, TriggerTypes.ActionKind.START_AGENT_RUN,
                objectNode("sessionId", SESSION.toString(), "prompt", "busy"), schedulePayload()));

        assertEquals(TriggerActionExecutor.Outcome.RETRYABLE, outcome.outcome());
        assertEquals("session_capacity_deferred", outcome.failureCode());
    }

    @Test
    void startWorkspaceJobPreservesAutomationSourceAndIdempotency() {
        Workspace workspace = workspace();
        when(workspaces.requireAccessibleWorkspace(WORKSPACE.toString(), OWNER.toString()))
                .thenReturn(workspace);
        when(grants.allowsUserOnly(any())).thenReturn(true);
        when(jobs.startForWorkspace(eq(WORKSPACE.toString()), eq(OWNER.toString()), any(),
                anyString(), eq(workspace), any()))
                .thenReturn(new WorkspaceJobStartService.StartOutcome(
                        Map.of("jobId", JOB.toString()), false));
        TriggerRecords.DeliveryContext context = context(TriggerTypes.EventType.JOB_TERMINAL,
                TriggerTypes.ActionKind.START_WORKSPACE_JOB,
                jobSpec(), jobPayload());

        TriggerActionExecutor.ActionOutcome outcome = jobAction.execute(context);

        assertEquals(TriggerActionExecutor.Outcome.SUCCEEDED, outcome.outcome());
        assertEquals("job:" + JOB, outcome.resultRef());
        ArgumentCaptor<WorkspaceJobStartService.StartRequest> request =
                ArgumentCaptor.forClass(WorkspaceJobStartService.StartRequest.class);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<TriggerRecords.Origin> origin =
                ArgumentCaptor.forClass(TriggerRecords.Origin.class);
        verify(jobs).startForWorkspace(eq(WORKSPACE.toString()), eq(OWNER.toString()),
                request.capture(), key.capture(), eq(workspace), origin.capture());
        assertEquals("automation", request.getValue().source());
        assertEquals("node", request.getValue().command());
        assertEquals(List.of("check.mjs"), request.getValue().args());
        assertEquals("workspace", request.getValue().scope());
        assertEquals("automation:" + context.claim().id(), key.getValue());
        assertEquals(expectedOrigin(context), origin.getValue());
    }

    @Test
    void workspaceJobCapacityRefusalIsRetryable() {
        Workspace workspace = workspace();
        when(workspaces.requireAccessibleWorkspace(WORKSPACE.toString(), OWNER.toString()))
                .thenReturn(workspace);
        when(grants.allowsUserOnly(any())).thenReturn(true);
        when(jobs.startForWorkspace(anyString(), anyString(), any(), anyString(), any(), any()))
                .thenThrow(new CpApiException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS,
                        "RESOURCE_EXHAUSTED", "runtime capacity is exhausted"));

        TriggerActionExecutor.ActionOutcome outcome = jobAction.execute(context(
                TriggerTypes.EventType.JOB_TERMINAL, TriggerTypes.ActionKind.START_WORKSPACE_JOB,
                objectNode("command", "node"), jobPayload()));

        assertEquals(TriggerActionExecutor.Outcome.RETRYABLE, outcome.outcome());
        assertEquals("RESOURCE_EXHAUSTED", outcome.failureCode());
    }

    @Test
    void missingOwnerPermissionDeadLettersBeforeAnyDomainCall() {
        when(participants.findById(PARTICIPANT)).thenReturn(Optional.of(agentParticipant()));
        when(sessionReads.findById(SESSION)).thenReturn(Optional.of(session()));
        when(grants.allowsUserOnly(any())).thenReturn(false);

        TriggerActionExecutor.ActionOutcome outcome = wakeAction.execute(context(
                TriggerTypes.EventType.CHAT_RUN_TERMINAL, TriggerTypes.ActionKind.WAKE_AGENT,
                objectNode("participantId", PARTICIPANT.toString()), terminalPayload()));

        assertEquals(TriggerActionExecutor.Outcome.DEAD_LETTER, outcome.outcome());
        assertEquals("forbidden", outcome.failureCode());
        verify(wakeDispatch, never()).fire(any(), anyString(), anyString(), anyString(), any(),
                any(), any(), any());
    }

    @Test
    void missingTargetsAndInvalidSpecsAreNotRetried() {
        when(participants.findById(PARTICIPANT)).thenReturn(Optional.empty());
        assertEquals(TriggerActionExecutor.Outcome.DEAD_LETTER, wakeAction.execute(context(
                TriggerTypes.EventType.CHAT_RUN_TERMINAL, TriggerTypes.ActionKind.WAKE_AGENT,
                objectNode("participantId", PARTICIPANT.toString()), terminalPayload())).outcome());

        when(sessionReads.findById(SESSION)).thenReturn(Optional.empty());
        assertEquals(TriggerActionExecutor.Outcome.TARGET_GONE, runAction.execute(context(
                TriggerTypes.EventType.SCHEDULE_DUE, TriggerTypes.ActionKind.START_AGENT_RUN,
                objectNode("sessionId", SESSION.toString(), "prompt", "gone"),
                schedulePayload())).outcome());

        assertEquals(TriggerActionExecutor.Outcome.DEAD_LETTER, runAction.execute(context(
                TriggerTypes.EventType.SCHEDULE_DUE, TriggerTypes.ActionKind.START_AGENT_RUN,
                objectNode("sessionId", SESSION.toString()), schedulePayload())).outcome());
    }

    @Test
    void workspaceJobRequiresAHumanOwner() {
        TriggerRecords.DeliveryContext context = context(TriggerTypes.EventType.JOB_TERMINAL,
                TriggerTypes.ActionKind.START_WORKSPACE_JOB, objectNode("command", "node"),
                jobPayload(), "agent", PRINCIPAL);

        TriggerActionExecutor.ActionOutcome outcome = jobAction.execute(context);

        assertEquals(TriggerActionExecutor.Outcome.DEAD_LETTER, outcome.outcome());
        assertEquals("unsupported_owner_kind", outcome.failureCode());
        verifyNoInteractions(jobs);
    }

    @Test
    void invalidWakeActionSpecIsDeadLetteredWithoutResolution() {
        TriggerActionExecutor.ActionOutcome outcome = wakeAction.execute(context(
                TriggerTypes.EventType.CHAT_RUN_TERMINAL, TriggerTypes.ActionKind.WAKE_AGENT,
                objectNode("participantId", PARTICIPANT.toString(), "url", "https://example.test"),
                terminalPayload()));

        assertEquals(TriggerActionExecutor.Outcome.DEAD_LETTER, outcome.outcome());
        assertEquals("invalid_action_spec", outcome.failureCode());
        verifyNoInteractions(participants);
    }

    @Test
    void faceFactsAreClosedAndActionMatrixRejectsAdviceOnAutomationEvents() {
        assertTrue(TriggerTypes.actionAllowed(TriggerTypes.ActionKind.START_AGENT_RUN,
                TriggerTypes.EventType.CALENDAR_STARTING_SOON));
        assertEquals(false, TriggerTypes.actionAllowed(TriggerTypes.ActionKind.ADVISE,
                TriggerTypes.EventType.SCHEDULE_DUE));
    }

    @Test
    void fifthAutomationLevelIsDeadLetteredBeforeTheActionRuns() {
        TriggerNotifyHumanAction notify = mock(TriggerNotifyHumanAction.class);
        TriggerWakeAgentAction wake = mock(TriggerWakeAgentAction.class);
        TriggerStartAgentRunAction startRun = mock(TriggerStartAgentRunAction.class);
        TriggerStartWorkspaceJobAction startJob = mock(TriggerStartWorkspaceJobAction.class);
        TriggerActionRegistry registry = new TriggerActionRegistry(
                notify, wake, startRun, startJob);

        TriggerActionExecutor.ActionOutcome outcome = registry.execute(context(
                TriggerTypes.EventType.CHAT_RUN_TERMINAL, TriggerTypes.ActionKind.WAKE_AGENT,
                objectNode("participantId", PARTICIPANT.toString()), terminalPayload(), 4));

        assertEquals(TriggerActionExecutor.Outcome.DEAD_LETTER, outcome.outcome());
        assertEquals("automation_depth_exceeded", outcome.failureCode());
        verifyNoInteractions(wake);
    }

    @Test
    void causalOriginRoundTripsThroughStoredJson() {
        UUID root = UUID.randomUUID();
        UUID causation = UUID.randomUUID();
        TriggerRecords.Origin expected = new TriggerRecords.Origin(root, causation, 3);

        assertEquals(expected, TriggerRecords.Origin.fromJson(expected.toJson()));
        assertEquals(new TriggerRecords.Origin(null, null, 0),
                TriggerRecords.Origin.fromJson(null));
    }

    private TriggerRecords.DeliveryContext context(
            TriggerTypes.EventType eventType,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec,
            ObjectNode payload) {
        return context(eventType, actionKind, actionSpec, payload, "user", OWNER, 0);
    }

    private TriggerRecords.DeliveryContext context(
            TriggerTypes.EventType eventType,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec,
            ObjectNode payload,
            String ownerKind,
            UUID ownerId) {
        return context(eventType, actionKind, actionSpec, payload, ownerKind, ownerId, 0);
    }

    private TriggerRecords.DeliveryContext context(
            TriggerTypes.EventType eventType,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec,
            ObjectNode payload,
            int automationDepth) {
        return context(eventType, actionKind, actionSpec, payload, "user", OWNER,
                automationDepth);
    }

    private TriggerRecords.DeliveryContext context(
            TriggerTypes.EventType eventType,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec,
            ObjectNode payload,
            String ownerKind,
            UUID ownerId,
            int automationDepth) {
        UUID deliveryId = UUID.randomUUID();
        TriggerRecords.DeliveryClaim claim = new TriggerRecords.DeliveryClaim(
                deliveryId, UUID.randomUUID(), UUID.randomUUID(), 1, "worker");
        UUID eventId = UUID.randomUUID();
        TriggerRecords.EventFact event = new TriggerRecords.EventFact(
                eventId, "event-" + deliveryId, eventType, WORKSPACE,
                eventType.sourceKind(), "source-1", TriggerTypes.ActorKind.USER, OWNER.toString(),
                "subject", "subject-1", 1L, eventType.visibility(), Instant.now(), Instant.now(),
                payload, null, null, null, automationDepth);
        TriggerRecords.Subscription subscription = new TriggerRecords.Subscription(
                UUID.randomUUID(), WORKSPACE, ownerKind, ownerId, eventType,
                JSON.createObjectNode(), TriggerTypes.requiredHandler(actionKind), actionKind,
                actionSpec, true, Instant.now(), 0, "user", OWNER);
        return new TriggerRecords.DeliveryContext(claim, event, subscription,
                Instant.now().plusSeconds(30));
    }

    private static TriggerRecords.Origin expectedOrigin(
            TriggerRecords.DeliveryContext context) {
        return new TriggerRecords.Origin(context.event().id(), context.event().id(), 1);
    }

    private static SessionParticipant agentParticipant() {
        SessionParticipant participant = new SessionParticipant();
        participant.setId(PARTICIPANT);
        participant.setSessionId(SESSION);
        participant.setPrincipalKind(SessionParticipant.KIND_AGENT);
        participant.setPrincipalId(PRINCIPAL);
        participant.setRespondPolicy(SessionParticipant.RESPOND_WHEN_MENTIONED);
        return participant;
    }

    private static SessionReadService.SessionPathView session() {
        return new SessionReadService.SessionPathView(SESSION, OWNER.toString(),
                WORKSPACE.toString(), PRINCIPAL.toString(), null, null, null, "chat");
    }

    private static Workspace workspace() {
        Workspace workspace = new Workspace();
        workspace.setId(WORKSPACE);
        workspace.setName("automation-test");
        workspace.setExecutionMode("docker");
        return workspace;
    }

    private static ObjectNode terminalPayload() {
        return objectNode("runId", RUN.toString(), "sessionId", SESSION.toString(),
                "status", "succeeded", "terminalOutcome", "completed",
                "terminalAt", Instant.now().toString());
    }

    private static ObjectNode schedulePayload() {
        return objectNode("scheduleId", UUID.randomUUID().toString(), "occurrenceKey", "occ-1",
                "scheduledFor", Instant.now().toString(), "ownerPrincipalId", OWNER.toString());
    }

    private static ObjectNode jobPayload() {
        return objectNode("jobId", JOB.toString(), "status", "succeeded", "scope", "workspace",
                "endedAt", Instant.now().toString());
    }

    private static ObjectNode jobSpec() {
        ObjectNode spec = objectNode("command", "node", "scope", "workspace");
        spec.putArray("args").add("check.mjs");
        return spec;
    }

    private static ObjectNode objectNode(String... keyValues) {
        ObjectNode node = JSON.createObjectNode();
        for (int index = 0; index < keyValues.length; index += 2) {
            String key = keyValues[index];
            String value = keyValues[index + 1];
            node.put(key, value);
        }
        return node;
    }
}
