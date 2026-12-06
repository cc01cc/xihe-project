package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventInput;
import com.cc01cc.p.xihe.cp.calendar.CalendarEvent.EventView;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderCommands;
import com.cc01cc.p.xihe.cp.scheduled.CalendarReminderOccurrence;
import com.cc01cc.p.xihe.cp.scheduled.ScheduledTaskReferenceLookup;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1782: actual provenance is an admission-free trust label.
 *
 * <p>Calendar actuals must remain readable regardless of whether they were human-confirmed,
 * Agent-reported, linked to a run, or system-observed. Only {@code human_confirmed} carries the
 * human-presence
 * metadata {@code confirmedByUserId}/{@code confirmedAt}.</p>
 */
class CalendarActualSourceSemanticsTest {

    private static final UUID OWNER = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID WORKSPACE = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID PRINCIPAL =
            UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID RUN = UUID.fromString("44444444-4444-4444-8444-444444444444");

    private CalendarEventRepository events;
    private CalendarRepository calendars;
    private CalendarWorkspaceAccess workspaceAccess;
    private CalendarRunLookup runs;
    private CalendarAgentLookup principals;
    private CalendarReminderCommands reminders;
    private CalendarService service;

    @BeforeEach
    void setUp() {
        events = Mockito.mock(CalendarEventRepository.class);
        calendars = Mockito.mock(CalendarRepository.class);
        workspaceAccess = Mockito.mock(CalendarWorkspaceAccess.class);
        runs = Mockito.mock(CalendarRunLookup.class);
        principals = Mockito.mock(CalendarAgentLookup.class);
        reminders = Mockito.mock(CalendarReminderCommands.class);
        CalendarAccess access = Mockito.mock(CalendarAccess.class);
        CalendarIdentitySupport identity = Mockito.mock(CalendarIdentitySupport.class);
        service = new CalendarService(events, calendars, workspaceAccess, runs, principals,
                access, identity, Mockito.mock(CalendarAudit.class),
                new ObjectMapper(), Mockito.mock(AuditLogger.class), reminders,
                Mockito.mock(ScheduledTaskReferenceLookup.class));
        when(identity.project(any(), any(), any()))
                .thenAnswer(invocation -> {
                    CalendarEvent row = invocation.getArgument(1);
                    return row.toView(row.getTitle(), row.getDescription(), List.of(), List.of(),
                            row.getScheduledTaskId(), row.getLinkedRunId(), row.getConclusion(),
                            row.isPreparationEnabled(), row.getActualSource(), row.getConfirmedAt(),
                            false, null, CalendarVisibility.defaultSettings());
                });
        when(identity.resolveHumanCreate(any(), any(), any()))
                .thenAnswer(invocation -> humanCalendar(OWNER));
        when(identity.resolveAgentCreate(any(), any()))
                .thenAnswer(invocation -> agentCalendar(PRINCIPAL));
        when(identity.mergeWorkspace(any(), any()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(identity.ownerUserIdOf(any(), any()))
                .thenAnswer(invocation -> {
                    CalendarSubject calendar = invocation.getArgument(0);
                    return CalendarSubject.OWNER_HUMAN.equals(calendar.getOwnerPrincipalKind())
                            ? calendar.getOwnerPrincipalId() : invocation.getArgument(1);
                });
        when(events.existsByOwnerUserIdAndOccurrenceKey(any(), any())).thenReturn(false);
    }

    @Test
    void humanCreatedActualIsImmediatelyHumanConfirmed() {
        Instant startsAt = Instant.now().plusSeconds(600);
        EventView view = service.createHuman(OWNER.toString(), null,
                actualInput("Human completed the review", null, startsAt));

        CalendarEvent saved = captureSaved();
        verify(reminders).arm(any(CalendarReminderOccurrence.class));
        assertEquals(CalendarEvent.ACTUAL_SOURCE_HUMAN_CONFIRMED, saved.getActualSource());
        assertEquals(OWNER, saved.getConfirmedByUserId());
        assertNotNull(saved.getConfirmedAt(), "human-authored actual is confirmed on creation");
        assertEquals(CalendarEvent.STATUS_CONFIRMED, view.status(),
                "user-authored actual takes effect immediately, without a second confirmation");
        assertEquals(CalendarEvent.ACTUAL_SOURCE_HUMAN_CONFIRMED, view.actualSource());
    }

    @Test
    void humanActualWithoutOutcomeIsAcceptedImmediately() {
        Instant startsAt = Instant.now().plusSeconds(600);
        EventView view = service.createHuman(OWNER.toString(), null,
                actualInput(null, null, startsAt));

        CalendarEvent saved = captureSaved();
        assertNull(saved.getConclusion(),
                "an outcome is descriptive, not an admission requirement");
        assertEquals(CalendarEvent.STATUS_CONFIRMED, saved.getStatus());
        assertEquals(CalendarEvent.ACTUAL_SOURCE_HUMAN_CONFIRMED, saved.getActualSource());
        assertEquals(OWNER, saved.getConfirmedByUserId());
        assertNotNull(saved.getConfirmedAt());
        assertNull(view.conclusion());
    }

    @Test
    void humanActualLinkedToRunUsesLinkedRunSourceWithoutClaimingHumanConfirmation() {
        UUID workspaceId = WORKSPACE;
        Instant startsAt = Instant.now().plusSeconds(600);
        when(runs.find(RUN)).thenReturn(Optional.of(
                new CalendarRunLookup.RunRef(RUN, OWNER, workspaceId)));

        EventView view = service.createHuman(OWNER.toString(), workspaceId,
                actualInput("Run completed the build", RUN, startsAt));

        CalendarEvent saved = captureSaved();
        assertEquals(CalendarEvent.ACTUAL_SOURCE_LINKED_RUN, saved.getActualSource());
        assertEquals(RUN, saved.getLinkedRunId());
        assertNull(saved.getConfirmedByUserId(),
                "a linked run records provenance, not human presence");
        assertNull(saved.getConfirmedAt());
        assertEquals(CalendarEvent.ACTUAL_SOURCE_LINKED_RUN, view.actualSource());
    }

    @Test
    void agentActualLinkedToRunUsesLinkedRunSourceWithoutHumanConfirmation() {
        when(principals.find(PRINCIPAL)).thenReturn(Optional.of(
                new CalendarAgentLookup.AgentRef(PRINCIPAL, OWNER, false)));
        when(workspaceAccess.isAgentBound(WORKSPACE, PRINCIPAL)).thenReturn(true);
        when(runs.find(RUN)).thenReturn(Optional.of(
                new CalendarRunLookup.RunRef(RUN, OWNER, WORKSPACE)));
        Instant startsAt = Instant.now().plusSeconds(600);

        EventView view = service.proposeForAgent(PRINCIPAL, OWNER, WORKSPACE,
                actualInput("Agent linked the build run", RUN, startsAt));

        CalendarEvent saved = captureSaved();
        assertEquals(CalendarEvent.CREATOR_AGENT, saved.getCreatorType());
        assertEquals(CalendarEvent.ACTUAL_SOURCE_LINKED_RUN, saved.getActualSource(),
                "a linked run outranks the author type for provenance");
        assertEquals(CalendarEvent.STATUS_CONFIRMED, saved.getStatus());
        assertNull(saved.getConfirmedByUserId(),
                "an Agent linked run is not human confirmation");
        assertNull(saved.getConfirmedAt());
        assertEquals(CalendarEvent.ACTUAL_SOURCE_LINKED_RUN, view.actualSource());
    }

    @Test
    void agentActualWithoutOutcomeIsAcceptedAsAgentReported() {
        when(principals.find(PRINCIPAL)).thenReturn(Optional.of(
                new CalendarAgentLookup.AgentRef(PRINCIPAL, OWNER, false)));
        when(workspaceAccess.isAgentBound(WORKSPACE, PRINCIPAL)).thenReturn(true);
        Instant startsAt = Instant.now().plusSeconds(600);

        EventView view = service.proposeForAgent(PRINCIPAL, OWNER, WORKSPACE,
                actualInput(null, null, startsAt));

        CalendarEvent saved = captureSaved();
        assertNull(saved.getConclusion(),
                "an Agent actual does not need a human-style outcome to be readable");
        assertEquals(CalendarEvent.STATUS_CONFIRMED, saved.getStatus());
        assertEquals(CalendarEvent.ACTUAL_SOURCE_AGENT_REPORTED, saved.getActualSource());
        assertNull(saved.getConfirmedByUserId());
        assertNull(saved.getConfirmedAt());
        assertNull(view.conclusion());
    }

    @Test
    void agentReportedActualIsReadableAndNeverFabricatesHumanConfirmation() {
        when(principals.find(PRINCIPAL)).thenReturn(Optional.of(
                new CalendarAgentLookup.AgentRef(PRINCIPAL, OWNER, false)));
        when(workspaceAccess.isAgentBound(WORKSPACE, PRINCIPAL)).thenReturn(true);
        Instant startsAt = Instant.now().plusSeconds(600);

        EventView view = service.proposeForAgent(PRINCIPAL, OWNER, WORKSPACE,
                actualInput("Agent completed the task", null, startsAt));

        CalendarEvent saved = captureSaved();
        assertEquals(CalendarEvent.CREATOR_AGENT, saved.getCreatorType());
        assertEquals(CalendarEvent.ACTUAL_SOURCE_AGENT_REPORTED, saved.getActualSource());
        assertEquals(CalendarEvent.STATUS_CONFIRMED, saved.getStatus(),
                "an Agent observation is an actual, not a pending proposal");
        assertNull(saved.getConfirmedByUserId(),
                "an Agent must not claim a human confirmed the observation");
        assertNull(saved.getConfirmedAt());
        assertEquals(CalendarEvent.ACTUAL_SOURCE_AGENT_REPORTED, view.actualSource());
        assertFalse(view.participants().stream()
                        .anyMatch(participant -> "owner".equals(participant.label())),
                "the agent-created actual does not inject the human owner as a participant");
    }

    @Test
    void actualListReturnsAllFourSourcesWithoutUsingSourceAsAdmission() {
        Instant from = Instant.now().minusSeconds(60);
        Instant to = Instant.now().plusSeconds(3600);
        List<CalendarEvent> rows = List.of(
                actualRow(CalendarEvent.ACTUAL_SOURCE_HUMAN_CONFIRMED, null),
                actualRow(CalendarEvent.ACTUAL_SOURCE_AGENT_REPORTED, null),
                actualRow(CalendarEvent.ACTUAL_SOURCE_LINKED_RUN, RUN),
                actualRow(CalendarEvent.ACTUAL_SOURCE_SYSTEM_OBSERVED, null));
        when(events
                .findByOwnerUserIdAndViewKindAndStartsAtLessThanAndEndsAtGreaterThanOrderByStartsAtAsc(
                        eq(OWNER), eq(CalendarEvent.VIEW_ACTUAL), any(), any()))
                .thenReturn(rows);

        List<EventView> views = service.listMine(OWNER.toString(), null,
                CalendarEvent.VIEW_ACTUAL, from, to);

        assertEquals(4, views.size(), "actual reads must not filter by provenance");
        assertEquals(List.of(
                CalendarEvent.ACTUAL_SOURCE_HUMAN_CONFIRMED,
                CalendarEvent.ACTUAL_SOURCE_AGENT_REPORTED,
                CalendarEvent.ACTUAL_SOURCE_LINKED_RUN,
                CalendarEvent.ACTUAL_SOURCE_SYSTEM_OBSERVED),
                views.stream().map(EventView::actualSource).toList());
    }

    @Test
    void systemObservedActualIsReadableWithoutHumanConfirmation() {
        Instant from = Instant.now().minusSeconds(60);
        Instant to = Instant.now().plusSeconds(3600);
        CalendarEvent row = actualRow(CalendarEvent.ACTUAL_SOURCE_SYSTEM_OBSERVED, null);
        when(events
                .findByOwnerUserIdAndViewKindAndStartsAtLessThanAndEndsAtGreaterThanOrderByStartsAtAsc(
                        eq(OWNER), eq(CalendarEvent.VIEW_ACTUAL), any(), any()))
                .thenReturn(List.of(row));

        List<EventView> views = service.listMine(OWNER.toString(), null,
                CalendarEvent.VIEW_ACTUAL, from, to);

        assertEquals(1, views.size());
        assertEquals(CalendarEvent.ACTUAL_SOURCE_SYSTEM_OBSERVED, views.get(0).actualSource());
        assertNull(views.get(0).confirmedByUserId());
        assertNull(views.get(0).confirmedAt());
    }

    @Test
    void unknownStoredActualSourceFailsClosed() {
        assertThrows(CpApiException.class,
                () -> CalendarInputs.requireStoredActualSource("human_guess"));
        assertEquals(CalendarEvent.ACTUAL_SOURCE_SYSTEM_OBSERVED,
                CalendarInputs.requireStoredActualSource(
                        CalendarEvent.ACTUAL_SOURCE_SYSTEM_OBSERVED));
    }

    @Test
    void actualReadReturnsUnlinkedRowsWithNoConclusion() {
        Instant from = Instant.now().minusSeconds(60);
        Instant to = Instant.now().plusSeconds(3600);
        CalendarEvent row = actualRow(CalendarEvent.ACTUAL_SOURCE_AGENT_REPORTED, null);
        row.setConclusion(null);
        when(events
                .findByOwnerUserIdAndViewKindAndStartsAtLessThanAndEndsAtGreaterThanOrderByStartsAtAsc(
                        eq(OWNER), eq(CalendarEvent.VIEW_ACTUAL), any(), any()))
                .thenReturn(List.of(row));

        List<EventView> views = service.listMine(OWNER.toString(), null,
                CalendarEvent.VIEW_ACTUAL, from, to);

        assertEquals(1, views.size(),
                "absence of an outcome must not hide an otherwise valid actual");
        assertNull(views.get(0).conclusion());
        assertEquals(CalendarEvent.ACTUAL_SOURCE_AGENT_REPORTED, views.get(0).actualSource());
    }

    private CalendarEvent captureSaved() {
        ArgumentCaptor<CalendarEvent> captor = ArgumentCaptor.forClass(CalendarEvent.class);
        verify(events).save(captor.capture());
        return captor.getValue();
    }

    private static EventInput actualInput(String conclusion, UUID linkedRunId, Instant startsAt) {
        return new EventInput(CalendarEvent.VIEW_ACTUAL, "Actual occurrence", null,
                startsAt, startsAt.plusSeconds(1800), "UTC", "busy", "async", "blocked",
                "private", null, null, linkedRunId, List.of(), List.of(), conclusion, false,
                null, null);
    }

    private static CalendarEvent actualRow(String actualSource, UUID linkedRunId) {
        CalendarEvent row = CalendarEvent.create();
        row.setCalendarId(UUID.randomUUID());
        row.setOwnerUserId(OWNER);
        row.setCreatorType(CalendarEvent.CREATOR_HUMAN);
        row.setViewKind(CalendarEvent.VIEW_ACTUAL);
        row.setStatus(CalendarEvent.STATUS_CONFIRMED);
        row.setTitle("Actual occurrence");
        row.setStartsAt(Instant.now().minusSeconds(60));
        row.setEndsAt(Instant.now().plusSeconds(600));
        row.setTimezone("UTC");
        row.setAvailability(CalendarEvent.AVAILABILITY_BUSY);
        row.setDisturbance(CalendarEvent.DISTURBANCE_ASYNC);
        row.setAgentQuestionPolicy(CalendarEvent.AGENT_QUESTIONS_BLOCKED);
        row.setOccurrenceKey("actual:" + actualSource);
        row.setActualSource(actualSource);
        row.setLinkedRunId(linkedRunId);
        return row;
    }

    private static CalendarSubject humanCalendar(UUID owner) {
        CalendarSubject row = CalendarSubject.create();
        row.setOwnerPrincipalKind(CalendarSubject.OWNER_HUMAN);
        row.setOwnerPrincipalId(owner);
        row.setName("Human calendar");
        row.setTimezone("UTC");
        row.setVisibilityDefault(CalendarVisibility.toJson(new ObjectMapper(),
                CalendarVisibility.defaultSettings()));
        row.setDefaultCalendar(true);
        return row;
    }

    private static CalendarSubject agentCalendar(UUID agent) {
        CalendarSubject row = CalendarSubject.create();
        row.setOwnerPrincipalKind(CalendarSubject.OWNER_AGENT);
        row.setOwnerPrincipalId(agent);
        row.setName("Agent calendar");
        row.setTimezone("UTC");
        row.setVisibilityDefault(CalendarVisibility.toJson(new ObjectMapper(),
                CalendarVisibility.defaultSettings()));
        row.setDefaultCalendar(true);
        return row;
    }
}
