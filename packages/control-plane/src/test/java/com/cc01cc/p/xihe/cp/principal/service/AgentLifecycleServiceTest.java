package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.auth.AgentRunTokenService;
import com.cc01cc.p.xihe.cp.chat.ChatRunCancellationService;
import com.cc01cc.p.xihe.cp.chat.SseEmitterManager;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTask;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskRepository;
import com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrenceLookup;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrence;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderProjectionService;
import com.cc01cc.p.xihe.cp.trigger.TriggerDeliveryStore;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentLifecycleServiceTest {

    private final AgentPrincipalRepository principals = mock(AgentPrincipalRepository.class);
    private final ChatRunRepository runs = mock(ChatRunRepository.class);
    private final SessionParticipantRepository participants = mock(SessionParticipantRepository.class);
    private final WorkspaceAgentRepository workspaceAgents = mock(WorkspaceAgentRepository.class);
    private final AgentRunTokenService runTokens = mock(AgentRunTokenService.class);
    private final ChatRunCancellationService cancellations = mock(ChatRunCancellationService.class);
    private final WakeScheduleProjectionService wakeProjections =
            mock(WakeScheduleProjectionService.class);
    private final ScheduledTaskRepository scheduledTasks =
            mock(ScheduledTaskRepository.class);
    private final TriggerDeliveryStore triggerDeliveries = mock(TriggerDeliveryStore.class);
    private final CalendarReminderProjectionService calendarReminders =
            mock(CalendarReminderProjectionService.class);
    private final CalendarReminderOccurrenceLookup.AgentCreatedEvents calendarEvents =
            mock(CalendarReminderOccurrenceLookup.AgentCreatedEvents.class);
    private final SseEmitterManager sse = mock(SseEmitterManager.class);
    private final AuthzContext authz = mock(AuthzContext.class);
    private final RequesterAuthority requesterAuthority = mock(RequesterAuthority.class);
    private final AuditLogger audit = mock(AuditLogger.class);
    private final AgentLifecycleService service = new AgentLifecycleService(
            principals, runs, participants, workspaceAgents, runTokens, cancellations, wakeProjections,
            scheduledTasks, triggerDeliveries, calendarReminders, calendarEvents, sse,
            authz, requesterAuthority, audit, new ObjectMapper(),
            mock(PlatformTransactionManager.class));

    @Test
    void disableStopsEveryParticipantRowAndRevokesTheLiveToken() {
        UUID actor = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        AgentPrincipal principal = principal(principalId, actor);
        SessionParticipant sessionRow = new SessionParticipant();
        sessionRow.setSessionId(UUID.randomUUID());
        sessionRow.setId(UUID.randomUUID());
        sessionRow.setPrincipalKind(SessionParticipant.KIND_AGENT);
        sessionRow.setPrincipalId(principalId);
        ChatRun run = mock(ChatRun.class);
        UUID runId = UUID.randomUUID();
        when(run.getId()).thenReturn(runId);
        when(run.getSessionId()).thenReturn(sessionRow.getSessionId().toString());
        when(authz.isInstanceSuper(actor)).thenReturn(true);
        when(requesterAuthority.holdsActionAtom(any(java.util.UUID.class), any(),
                any(), any())).thenReturn(false);
        when(principals.findByIdForUpdate(principalId)).thenReturn(Optional.of(principal));
        when(principals.findById(principalId)).thenReturn(Optional.of(principal));
        when(participants.findByPrincipalKindAndPrincipalId(
                SessionParticipant.KIND_AGENT, principalId)).thenReturn(List.of(sessionRow));
        when(runs.findByAgentPrincipalIdAndStatusIn(principalId,
                ChatRunCancellationService.NON_TERMINAL_STATUSES)).thenReturn(List.of(run));
        when(runs.findById(runId)).thenReturn(Optional.of(
                terminalRun(runId, sessionRow.getSessionId().toString())));
        when(runTokens.revokeForRun(run.getId())).thenReturn(1);
        when(cancellations.cancelSerialized(run.getId().toString(), run.getSessionId(),
                null, null, "agent_disabled"))
                .thenReturn(new ChatRunCancellationService.CancelClaim(
                        ChatRunCancellationService.CancelOutcome.CLAIMED, "cancelling"));
        ScheduledTask scheduled = ScheduledTask.create();
        scheduled.setId(UUID.randomUUID());
        scheduled.setAgentPrincipalId(principalId);
        scheduled.setStatus(ScheduledTask.STATUS_SCHEDULED);
        when(scheduledTasks.findByAgentPrincipalIdAndStatusIn(principalId,
                List.of(ScheduledTask.STATUS_SCHEDULED, ScheduledTask.STATUS_FIRING,
                        ScheduledTask.STATUS_MISSED))).thenReturn(List.of(scheduled));
        when(scheduledTasks.markCancelled(scheduled.getId(),
                List.of(ScheduledTask.STATUS_SCHEDULED), "agent_disabled")).thenReturn(1);
        when(calendarEvents.liveEventIdsCreatedByAgent(principalId)).thenReturn(List.of());

        assertTrue(service.disable(actor, principalId));
        assertNotNull(principal.getDisabledAt());
        assertNotNull(sessionRow.getDisabledAt());
        verify(wakeProjections).cancelProjection(sessionRow);
        verify(cancellations).cancelSerialized(run.getId().toString(), run.getSessionId(),
                null, null, "agent_disabled");
        verify(scheduledTasks).markCancelled(scheduled.getId(),
                List.of(ScheduledTask.STATUS_SCHEDULED), "agent_disabled");
        verify(runTokens).revokeForRun(run.getId());
        verify(triggerDeliveries).cancelPendingForAgentOwner(principalId, "agent_disabled");
        verify(triggerDeliveries).cancelPendingWakeForAgent(principalId, "agent_disabled");
        verify(sse).send(sessionRow.getSessionId().toString(), "agent_principal_disabled",
                java.util.Map.of("principalId", principalId.toString(),
                        "sessionId", sessionRow.getSessionId().toString(),
                        "reason", "agent_disabled",
                        "cancellationFailures", java.util.List.of()));
        verify(audit).recordDurableChange(org.mockito.ArgumentMatchers.eq(actor.toString()),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq("agent_principal_disabled"),
                org.mockito.ArgumentMatchers.eq("agent_principal"),
                org.mockito.ArgumentMatchers.eq(principalId.toString()), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void cancellationFailureIsReportedInTheLifecycleFrameAndDoesNotShortCircuitIt() {
        UUID actor = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        AgentPrincipal principal = principal(principalId, actor);
        SessionParticipant row = new SessionParticipant();
        row.setSessionId(sessionId);
        row.setId(UUID.randomUUID());
        row.setPrincipalKind(SessionParticipant.KIND_AGENT);
        row.setPrincipalId(principalId);
        ChatRun run = mock(ChatRun.class);
        UUID runId = UUID.randomUUID();
        when(run.getId()).thenReturn(runId);
        when(run.getSessionId()).thenReturn(sessionId.toString());
        when(authz.isInstanceSuper(actor)).thenReturn(true);
        when(requesterAuthority.holdsActionAtom(any(java.util.UUID.class), any(),
                any(), any())).thenReturn(false);
        when(principals.findByIdForUpdate(principalId)).thenReturn(Optional.of(principal));
        when(principals.findById(principalId)).thenReturn(Optional.of(principal));
        when(participants.findByPrincipalKindAndPrincipalId(
                SessionParticipant.KIND_AGENT, principalId)).thenReturn(List.of(row));
        when(runs.findByAgentPrincipalIdAndStatusIn(principalId,
                ChatRunCancellationService.NON_TERMINAL_STATUSES)).thenReturn(List.of(run));
        ChatRun notTerminal = new ChatRun();
        notTerminal.setId(runId);
        notTerminal.setSessionId(sessionId.toString());
        notTerminal.setStatus("running");
        when(runs.findById(runId)).thenReturn(Optional.of(notTerminal));
        when(runTokens.revokeForRun(runId)).thenReturn(1);
        when(cancellations.cancelSerialized(runId.toString(), sessionId.toString(),
                null, null, "agent_disabled"))
                .thenThrow(new IllegalStateException("remote cancel unavailable"));

        assertTrue(service.disable(actor, principalId));
        verify(runTokens).revokeForRun(runId);
        verify(sse).send(sessionId.toString(), "agent_principal_disabled",
                java.util.Map.of("principalId", principalId.toString(),
                        "sessionId", sessionId.toString(),
                        "reason", "agent_disabled",
                        "cancellationFailures", java.util.List.of(runId.toString())));
        verify(audit).recordDurableChange(
                org.mockito.ArgumentMatchers.eq(actor.toString()),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq("agent_principal_cancel_failed"),
                org.mockito.ArgumentMatchers.eq("agent_principal"),
                org.mockito.ArgumentMatchers.eq(principalId.toString()),
                org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void enableOnlyRestoresAdmissionAndNeverRevivesOldRunOrToken() {
        UUID actor = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        AgentPrincipal principal = principal(principalId, actor);
        principal.setDisabledAt(java.time.Instant.now());
        when(principals.findByIdForUpdate(principalId)).thenReturn(Optional.of(principal));
        when(authz.isInstanceSuper(actor)).thenReturn(true);
        when(requesterAuthority.holdsActionAtom(any(java.util.UUID.class), any(),
                any(), any())).thenReturn(false);
        when(principals.findByIdForUpdate(principalId)).thenReturn(Optional.of(principal));
        when(principals.findById(principalId)).thenReturn(Optional.of(principal));
        when(participants.findByPrincipalKindAndPrincipalId(
                SessionParticipant.KIND_AGENT, principalId)).thenReturn(List.of());
        when(runs.findByAgentPrincipalIdAndStatusIn(any(UUID.class), any())).thenReturn(List.of());
        when(scheduledTasks.findByAgentPrincipalIdAndStatusIn(any(UUID.class), any()))
                .thenReturn(List.of());

        assertTrue(service.enable(actor, principalId));
        assertNull(principal.getDisabledAt());
        verify(runTokens, org.mockito.Mockito.never()).revokeForRun(any());
    }

    @Test
    void aSecondDisableIsIdempotent() {
        UUID actor = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        AgentPrincipal principal = principal(principalId, actor);
        principal.setDisabledAt(java.time.Instant.now());
        when(authz.isInstanceSuper(actor)).thenReturn(true);
        when(principals.findById(principalId)).thenReturn(Optional.of(principal));
        when(principals.findByIdForUpdate(principalId)).thenReturn(Optional.of(principal));

        assertFalse(service.disable(actor, principalId));
    }

    @Test
    void accountCascadeTransfersTheOwnerUnderTheRowLockAndRunsTheSameSideEffects() {
        UUID account = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        UUID replacement = UUID.randomUUID();
        AgentPrincipal principal = principal(principalId, account);
        SessionParticipant row = new SessionParticipant();
        row.setSessionId(UUID.randomUUID());
        row.setPrincipalKind(SessionParticipant.KIND_AGENT);
        row.setPrincipalId(principalId);
        ChatRun run = mock(ChatRun.class);
        UUID runId = UUID.randomUUID();
        when(run.getId()).thenReturn(runId);
        when(run.getSessionId()).thenReturn(row.getSessionId().toString());
        when(principals.findByIdForUpdate(principalId)).thenReturn(Optional.of(principal));
        when(participants.findByPrincipalKindAndPrincipalId(
                SessionParticipant.KIND_AGENT, principalId)).thenReturn(List.of(row));
        when(runs.findByAgentPrincipalIdAndStatusIn(principalId,
                ChatRunCancellationService.NON_TERMINAL_STATUSES)).thenReturn(List.of(run));
        when(runs.findById(runId)).thenReturn(Optional.of(
                terminalRun(runId, row.getSessionId().toString())));
        when(runTokens.revokeForRun(run.getId())).thenReturn(1);
        when(cancellations.cancelSerialized(run.getId().toString(), run.getSessionId(),
                null, null, "agent_disabled"))
                .thenReturn(new ChatRunCancellationService.CancelClaim(
                        ChatRunCancellationService.CancelOutcome.CLAIMED, "cancelling"));
        when(scheduledTasks.findByAgentPrincipalIdAndStatusIn(principalId,
                List.of(ScheduledTask.STATUS_SCHEDULED, ScheduledTask.STATUS_FIRING,
                        ScheduledTask.STATUS_MISSED))).thenReturn(List.of());

        assertTrue(service.disableForAccountCascade(account, principalId, replacement));
        assertNotNull(principal.getDisabledAt());
        assertEquals(replacement, principal.getAgentOwnerUserId(),
                "the replacement owner is written by the single lifecycle writer");
        verify(runTokens).revokeForRun(run.getId());
        verify(wakeProjections).cancelProjection(row);
        verify(audit).recordDurableChange(org.mockito.ArgumentMatchers.eq(account.toString()),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq("agent_principal_disabled"),
                org.mockito.ArgumentMatchers.eq("agent_principal"),
                org.mockito.ArgumentMatchers.eq(principalId.toString()),
                org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void accountCascadeStillTransfersAnAlreadyDisabledAgentAndNeverCountsItTwice() {
        UUID account = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        UUID replacement = UUID.randomUUID();
        AgentPrincipal principal = principal(principalId, account);
        principal.setDisabledAt(java.time.Instant.now());
        when(principals.findByIdForUpdate(principalId)).thenReturn(Optional.of(principal));

        assertFalse(service.disableForAccountCascade(account, principalId, replacement),
                "the account cascade reports only transitions it performed");
        assertEquals(replacement, principal.getAgentOwnerUserId(),
                "V247 still requires an ACTIVE owner after the account becomes DISABLED");
    }

    @Test
    void aNonOwnerWithoutSuperAuthorityCannotDisableOrEnable() {
        UUID actor = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        AgentPrincipal principal = principal(principalId, UUID.randomUUID());
        when(authz.isInstanceSuper(actor)).thenReturn(false);
        when(requesterAuthority.holdsActionAtom(any(UUID.class), anyString(),
                nullable(UUID.class))).thenReturn(false);
        when(requesterAuthority.holdsActionAtom(any(UUID.class), anyString(), anyString(),
                nullable(UUID.class))).thenReturn(false);
        when(principals.findById(principalId)).thenReturn(Optional.of(principal));

        var refused = org.junit.jupiter.api.Assertions.assertThrows(
                com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> service.disable(actor, principalId));
        org.junit.jupiter.api.Assertions.assertEquals("AGENT_LIFECYCLE_FORBIDDEN", refused.getCode());
    }

    @Test
    void aLifecycleManagerCanDisableWithoutBeingOwnerOrSuper() {
        UUID actor = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        AgentPrincipal principal = principal(principalId, UUID.randomUUID());
        when(authz.isInstanceSuper(actor)).thenReturn(false);
        when(requesterAuthority.holdsActionAtom(actor,
                ToolFaceRegistry.ACTION_AGENT_LIFECYCLE_MANAGE, null)).thenReturn(true);
        when(requesterAuthority.holdsActionAtom(any(java.util.UUID.class), any(),
                any(), any())).thenReturn(false);
        when(principals.findById(principalId)).thenReturn(Optional.of(principal));
        when(principals.findByIdForUpdate(principalId)).thenReturn(Optional.of(principal));
        when(participants.findByPrincipalKindAndPrincipalId(any(), any())).thenReturn(List.of());
        when(runs.findByAgentPrincipalIdAndStatusIn(any(), any())).thenReturn(List.of());
        when(scheduledTasks.findByAgentPrincipalIdAndStatusIn(any(), any())).thenReturn(List.of());

        assertTrue(service.disable(actor, principalId));
    }

    /**
     * task-2022 acceptance: disable cancels each live Agent-created event's reminder exactly once,
     * and enable restores admission only — it must never re-arm a cancelled reminder.
     */
    @Test
    void disableCancelsRemindersForAgentCreatedEventsAndEnableDoesNotRearmThem() {
        UUID actor = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        AgentPrincipal principal = principal(principalId, actor);
        UUID firstEvent = UUID.randomUUID();
        UUID secondEvent = UUID.randomUUID();
        when(authz.isInstanceSuper(actor)).thenReturn(true);
        when(requesterAuthority.holdsActionAtom(any(java.util.UUID.class), any(),
                any(), any())).thenReturn(false);
        when(principals.findByIdForUpdate(principalId)).thenReturn(Optional.of(principal));
        when(principals.findById(principalId)).thenReturn(Optional.of(principal));
        when(participants.findByPrincipalKindAndPrincipalId(any(), any())).thenReturn(List.of());
        when(runs.findByAgentPrincipalIdAndStatusIn(any(), any())).thenReturn(List.of());
        when(scheduledTasks.findByAgentPrincipalIdAndStatusIn(any(), any())).thenReturn(List.of());
        // Already terminal: enable() below must flip the row back to active, not re-arm reminders.
        principal.setDisabledAt(null);
        when(calendarEvents.liveEventIdsCreatedByAgent(principalId))
                .thenReturn(List.of(firstEvent, secondEvent));

        assertTrue(service.disable(actor, principalId));

        verify(calendarReminders).cancelUnpublished(firstEvent, "agent_disabled");
        verify(calendarReminders).cancelUnpublished(secondEvent, "agent_disabled");
        verify(calendarReminders, org.mockito.Mockito.never()).arm(any(CalendarReminderOccurrence.class));
        verify(calendarReminders, org.mockito.Mockito.never())
                .arm(any(CalendarReminderOccurrence.class), any(Integer.class));

        assertTrue(service.enable(actor, principalId));
        assertNull(principal.getDisabledAt());
        verify(calendarReminders, org.mockito.Mockito.never()).arm(any(CalendarReminderOccurrence.class));
        verify(calendarReminders, org.mockito.Mockito.never())
                .arm(any(CalendarReminderOccurrence.class), any(Integer.class));
    }

    @Test
    void aFailedCalendarReminderCleanupDoesNotRollBackTheDisable() {
        UUID actor = UUID.randomUUID();
        UUID principalId = UUID.randomUUID();
        AgentPrincipal principal = principal(principalId, actor);
        UUID brokenEvent = UUID.randomUUID();
        UUID healthyEvent = UUID.randomUUID();
        when(authz.isInstanceSuper(actor)).thenReturn(true);
        when(requesterAuthority.holdsActionAtom(any(java.util.UUID.class), any(),
                any(), any())).thenReturn(false);
        when(principals.findByIdForUpdate(principalId)).thenReturn(Optional.of(principal));
        when(principals.findById(principalId)).thenReturn(Optional.of(principal));
        when(participants.findByPrincipalKindAndPrincipalId(any(), any())).thenReturn(List.of());
        when(runs.findByAgentPrincipalIdAndStatusIn(any(), any())).thenReturn(List.of());
        when(scheduledTasks.findByAgentPrincipalIdAndStatusIn(any(), any())).thenReturn(List.of());
        when(calendarEvents.liveEventIdsCreatedByAgent(principalId))
                .thenReturn(List.of(brokenEvent, healthyEvent));
        org.mockito.Mockito.doThrow(new IllegalStateException("calendar read unavailable"))
                .when(calendarReminders).cancelUnpublished(brokenEvent, "agent_disabled");

        assertTrue(service.disable(actor, principalId));
        assertNotNull(principal.getDisabledAt());
        verify(calendarReminders).cancelUnpublished(healthyEvent, "agent_disabled");
        verify(audit).recordDurableChange(
                org.mockito.ArgumentMatchers.eq(actor.toString()),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq("agent_principal_cancel_failed"),
                org.mockito.ArgumentMatchers.eq("agent_principal"),
                org.mockito.ArgumentMatchers.eq(principalId.toString()),
                org.mockito.ArgumentMatchers.contains(brokenEvent.toString()));
    }

    private static AgentPrincipal principal(UUID id, UUID owner) {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setId(id);
        principal.setAgentOwnerUserId(owner);
        return principal;
    }

    private static ChatRun terminalRun(UUID runId, String sessionId) {
        ChatRun run = new ChatRun();
        run.setId(runId);
        run.setSessionId(sessionId);
        run.setStatus("cancelled");
        run.setTerminalAt(Instant.now());
        return run;
    }
}
