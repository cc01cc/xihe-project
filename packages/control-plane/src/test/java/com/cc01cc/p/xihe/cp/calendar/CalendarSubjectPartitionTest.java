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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** task-1920: an acting-user Agent row belongs to the Session owner, never to the Agent Owner. */
class CalendarSubjectPartitionTest {

    private static final UUID AGENT_OWNER =
            UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID USER_A = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID USER_B = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID AGENT = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID WORKSPACE =
            UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final String CONTENT_VISIBILITY_POLICY = "owner_content_always";

    private CalendarEventRepository events;
    private CalendarRepository calendars;
    private CalendarAgentLookup principals;
    private CalendarWorkspaceAccess workspaceAccess;
    private CalendarSubjectContextResolver subjectContext;
    private CalendarIdentitySupport identity;
    private CalendarReminderCommands reminders;
    private AuditLogger audit;
    private CalendarAccess access;
    private CalendarService service;
    private CalendarSubject agentCalendar;

    @BeforeEach
    void setUp() {
        events = Mockito.mock(CalendarEventRepository.class);
        calendars = Mockito.mock(CalendarRepository.class);
        workspaceAccess = Mockito.mock(CalendarWorkspaceAccess.class);
        principals = Mockito.mock(CalendarAgentLookup.class);
        subjectContext = Mockito.mock(CalendarSubjectContextResolver.class);
        access = Mockito.mock(CalendarAccess.class);
        identity = Mockito.mock(CalendarIdentitySupport.class);
        reminders = Mockito.mock(CalendarReminderCommands.class);
        audit = Mockito.mock(AuditLogger.class);
        service = new CalendarService(events, calendars, workspaceAccess,
                Mockito.mock(CalendarRunLookup.class), principals, access, identity,
                subjectContext, Mockito.mock(CalendarAudit.class), new ObjectMapper(), audit,
                reminders, Mockito.mock(ScheduledTaskReferenceLookup.class));

        agentCalendar = newCalendar();
        when(identity.resolveAgentCreate(any(), any())).thenReturn(agentCalendar);
        when(identity.mergeWorkspace(any(), any()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(identity.ownerUserIdOf(any(), any())).thenReturn(AGENT_OWNER);
        when(identity.project(any(), any(), any())).thenAnswer(invocation -> {
            UUID actor = invocation.getArgument(0);
            CalendarEvent row = invocation.getArgument(1);
            if (row.getSubjectUserId() != null && !row.getSubjectUserId().equals(actor)) {
                return row.toView(null, null, List.of(), List.of(), null, null, null, false,
                        null, null, true, "subject_partition_masked",
                        CalendarVisibility.defaultSettings());
            }
            return row.toView(row.getTitle(), row.getDescription(), List.of(), List.of(),
                    row.getScheduledTaskId(), row.getLinkedRunId(), row.getConclusion(),
                    row.isPreparationEnabled(), row.getActualSource(), row.getConfirmedAt(),
                    false, null, CalendarVisibility.defaultSettings());
        });
        when(events.existsByCalendarPartition(any(), any(), any())).thenReturn(false);
        when(workspaceAccess.isAgentBound(WORKSPACE, AGENT)).thenReturn(true);
        when(principals.find(AGENT)).thenReturn(Optional.of(
                new CalendarAgentLookup.AgentRef(AGENT, AGENT_OWNER, false)));
        when(calendars.findById(agentCalendar.getId())).thenReturn(Optional.of(agentCalendar));
        when(access.resolve(any(), any(), any(), any())).thenReturn(
                new CalendarAccess.Decision(CalendarAccess.Group.MEMBER, false, true,
                        CalendarVisibility.ownerSettings(), false));
    }

    @Test
    void actingUserAgentWritesSubjectFromTheVerifiedSessionOwner() {
        when(subjectContext.resolve(AGENT)).thenReturn(Optional.of(USER_A));
        when(subjectContext.isActingUserPartition(AGENT)).thenReturn(true);

        service.proposeForAgent(AGENT, AGENT_OWNER, WORKSPACE, input("key-write"));

        CalendarEvent saved = captureSaved();
        assertEquals(USER_A, saved.getSubjectUserId());
        assertEquals(AGENT_OWNER, saved.getOwnerUserId());
        assertEquals(agentCalendar.getId(), saved.getCalendarId());
        assertEquals(CalendarEvent.CREATOR_AGENT, saved.getCreatorType());
    }

    @Test
    void missingActingUserContextFailsClosed() {
        when(subjectContext.resolve(AGENT)).thenReturn(Optional.empty());
        when(subjectContext.isActingUserPartition(AGENT)).thenReturn(true);

        CpApiException denied = assertThrows(CpApiException.class,
                () -> service.proposeForAgent(AGENT, AGENT_OWNER, WORKSPACE,
                        input("key-missing-context")));

        assertEquals(org.springframework.http.HttpStatus.FORBIDDEN, denied.getStatus());
        verify(events, never()).save(any());
    }

    @Test
    void principalPartitionKeepsSubjectNull() {
        when(subjectContext.resolve(AGENT)).thenReturn(Optional.empty());
        when(subjectContext.isActingUserPartition(AGENT)).thenReturn(false);

        service.proposeForAgent(AGENT, AGENT_OWNER, WORKSPACE, input("key-principal"));

        assertNull(captureSaved().getSubjectUserId());
    }

    @Test
    void agentReminderBelongsToTheSubjectNotTheOwner() {
        CalendarReminderOccurrence occurrence =
                CalendarReminderOccurrenceFactory.from(subjectRow(USER_A));

        assertEquals(USER_A, occurrence.ownerUserId());
        assertTrue(occurrence.humanParticipantIds().contains(USER_A.toString()));
        assertFalse(occurrence.humanParticipantIds().contains(AGENT_OWNER.toString()));
    }

    @Test
    void subjectNullRowsKeepReminderOwnership() {
        CalendarReminderOccurrence occurrence =
                CalendarReminderOccurrenceFactory.from(subjectRow(null));

        assertEquals(AGENT_OWNER, occurrence.ownerUserId());
        assertTrue(occurrence.humanParticipantIds().contains(AGENT_OWNER.toString()));
    }

    @Test
    void ownerCannotChangeAnotherSubjectsOccurrence() {
        CalendarEvent row = subjectRow(USER_A);
        when(events.findById(any())).thenReturn(Optional.of(row));

        CpApiException denied = assertThrows(CpApiException.class,
                () -> service.cancel(AGENT_OWNER.toString(), row.getId(), row.getRevision()));

        assertEquals("CALENDAR_FORBIDDEN", denied.getCode());
        verify(events, never()).casStatus(any(), any(), anyLong(), any(), any(), any());
    }

    @Test
    void subjectPartitionOwnershipIsExclusive() {
        CalendarEvent row = subjectRow(USER_A);

        assertTrue(CalendarIdentitySupport.subjectPartitionOwned(USER_A, row));
        assertFalse(CalendarIdentitySupport.subjectPartitionOwned(USER_B, row));
        assertFalse(CalendarIdentitySupport.ownsPartition(AGENT_OWNER, row));
        assertEquals(USER_A, CalendarIdentitySupport.partitionUserId(row));
    }

    @Test
    void ownerProjectionOfAnotherSubjectRowIsRestrictedMetadata() {
        CalendarAccess access = Mockito.mock(CalendarAccess.class);
        when(access.resolve(eq(AGENT_OWNER), eq(agentCalendar), any(), any())).thenReturn(
                new CalendarAccess.Decision(CalendarAccess.Group.AGENT, true, false,
                        CalendarVisibility.fullForOwner(), false));
        CalendarIdentitySupport visible = new CalendarIdentitySupport(calendars, principals,
                access, workspaceAccess, Mockito.mock(CalendarAudit.class), new ObjectMapper(),
                noDisclosure());
        CalendarEvent row = subjectRow(USER_A);

        EventView view = visible.project(AGENT_OWNER, row, null);

        assertNull(view.title());
        assertNull(view.description());
        assertNull(view.conclusion());
        assertTrue(view.participants().isEmpty());
        assertTrue(view.refs().isEmpty());
        assertTrue(view.masked());
        assertEquals("subject_partition_masked", view.maskedReason());
        // task-2021 3b: a masked projection must not carry the real occurrence key, since it
        // correlates the row back to a run or a recurring schedule. The placeholder is constant.
        assertEquals(CalendarEvent.MASKED_OCCURRENCE_KEY, view.occurrenceKey());
        verify(audit, never()).recordDurableChange(any(), any(), any(), any(), any(), any(),
                any());
    }

    @Test
    void subjectReadsItsOwnRowInFull() {
        CalendarAccess access = Mockito.mock(CalendarAccess.class);
        when(access.resolve(eq(USER_A), eq(agentCalendar), any(), any())).thenReturn(
                new CalendarAccess.Decision(CalendarAccess.Group.MEMBER, false, true,
                        CalendarVisibility.ownerSettings(), false));
        CalendarIdentitySupport visible = new CalendarIdentitySupport(calendars, principals,
                access, workspaceAccess, Mockito.mock(CalendarAudit.class), new ObjectMapper(),
                noDisclosure());

        EventView view = visible.project(USER_A, subjectRow(USER_A), null);

        assertEquals("A private plan", view.title());
        assertEquals("Private body", view.description());
    }

    @Test
    void subscriberCannotSeeAnotherSubjectsRow() {
        CalendarAccess access = Mockito.mock(CalendarAccess.class);
        when(access.resolve(eq(USER_B), eq(agentCalendar), any(), any())).thenReturn(
                new CalendarAccess.Decision(CalendarAccess.Group.MEMBER, false, true,
                        CalendarVisibility.ownerSettings(), false));
        CalendarIdentitySupport visible = new CalendarIdentitySupport(calendars, principals,
                access, workspaceAccess, Mockito.mock(CalendarAudit.class), new ObjectMapper(),
                noDisclosure());

        assertNull(visible.project(USER_B, subjectRow(USER_A), null));
    }

    /**
     * task-1920 hard criterion: the Agent Owner is not a shortcut. When the Agent policy grants a
     * body read (consent / always / audited break-glass), the projector asks the disclosure port
     * with facts derived from the row, and only then emits the real title/body.
     */
    @Test
    void ownerSeesAnotherSubjectsBodyOnlyThroughTheDisclosureDecision() {
        CalendarAccess access = Mockito.mock(CalendarAccess.class);
        when(access.resolve(eq(AGENT_OWNER), eq(agentCalendar), any(), any())).thenReturn(
                new CalendarAccess.Decision(CalendarAccess.Group.AGENT, true, false,
                        CalendarVisibility.fullForOwner(), false));
        when(principals.find(AGENT)).thenReturn(Optional.of(
                new CalendarAgentLookup.AgentRef(AGENT, AGENT_OWNER, false,
                        CONTENT_VISIBILITY_POLICY)));
        CalendarOwnerDisclosure granted = Mockito.mock(CalendarOwnerDisclosure.class);
        CalendarEvent row = subjectRow(USER_A);
        String eventId = row.getId().toString();
        when(granted.mayListOwnerMetadata(AGENT_OWNER, AGENT, USER_A, eventId)).thenReturn(true);
        when(granted.mayReadOwnerContent(AGENT_OWNER, AGENT, USER_A, eventId, null,
                CONTENT_VISIBILITY_POLICY)).thenReturn(true);
        CalendarIdentitySupport visible = new CalendarIdentitySupport(calendars, principals,
                access, workspaceAccess, Mockito.mock(CalendarAudit.class), new ObjectMapper(),
                granted);

        EventView view = visible.project(AGENT_OWNER, row, null);

        assertEquals("A private plan", view.title());
        assertEquals("Private body", view.description());
        verify(granted).mayReadOwnerContent(AGENT_OWNER, AGENT, USER_A, eventId, null,
                CONTENT_VISIBILITY_POLICY);
    }

    /**
     * Break-glass is its own audited door: it is not the Agent Owner, so it must not be routed
     * through the Owner consent guard; the access row is written by CalendarAccess instead.
     */
    @Test
    void breakGlassReadsTheBodyWithoutTheOwnerDisclosureDecision() {
        CalendarAccess access = Mockito.mock(CalendarAccess.class);
        when(access.resolve(eq(AGENT_OWNER), eq(agentCalendar), any(), any())).thenReturn(
                new CalendarAccess.Decision(CalendarAccess.Group.AGENT, false, false,
                        CalendarVisibility.fullForOwner(), true));
        CalendarOwnerDisclosure disclosure = Mockito.mock(CalendarOwnerDisclosure.class);
        CalendarEvent row = subjectRow(USER_A);
        CalendarIdentitySupport visible = new CalendarIdentitySupport(calendars, principals,
                access, workspaceAccess, Mockito.mock(CalendarAudit.class), new ObjectMapper(),
                disclosure);

        EventView view = visible.project(AGENT_OWNER, row, "incident-42");

        assertEquals("A private plan", view.title());
        verify(disclosure, never()).mayReadOwnerContent(any(), any(), any(), any(), any(),
                any());
    }

    /** A row whose Agent author is unknown cannot be granted: metadata only, never a body. */
    @Test
    void ownerGetsMetadataWhenTheRowHasNoAgentAuthor() {
        CalendarAccess access = Mockito.mock(CalendarAccess.class);
        when(access.resolve(eq(AGENT_OWNER), eq(agentCalendar), any(), any())).thenReturn(
                new CalendarAccess.Decision(CalendarAccess.Group.AGENT, true, false,
                        CalendarVisibility.fullForOwner(), false));
        CalendarIdentitySupport visible = new CalendarIdentitySupport(calendars, principals,
                access, workspaceAccess, Mockito.mock(CalendarAudit.class), new ObjectMapper(),
                Mockito.mock(CalendarOwnerDisclosure.class));
        CalendarEvent row = subjectRow(USER_A);
        row.setCreatedByAgentPrincipalId(null);

        EventView view = visible.project(AGENT_OWNER, row, null);

        assertNull(view.title());
        assertTrue(view.masked());
        assertEquals("subject_partition_masked", view.maskedReason());
    }

    /**
     * A row must never silently disappear just because the body policy refuses it. If the Owner
     * may not even know the row exists, the projector drops it; that is the failure mode this
     * test pins so the earlier "no disclosure -> hidden" bug cannot come back unnoticed.
     */
    @Test
    void ownerLosesTheRowOnlyWhenTheMetadataQuestionIsAlsoRefused() {
        CalendarAccess access = Mockito.mock(CalendarAccess.class);
        when(access.resolve(eq(AGENT_OWNER), eq(agentCalendar), any(), any())).thenReturn(
                new CalendarAccess.Decision(CalendarAccess.Group.AGENT, true, false,
                        CalendarVisibility.fullForOwner(), false));
        when(principals.find(AGENT)).thenReturn(Optional.of(
                new CalendarAgentLookup.AgentRef(AGENT, AGENT_OWNER, false,
                        CONTENT_VISIBILITY_POLICY)));
        CalendarIdentitySupport visible = new CalendarIdentitySupport(calendars, principals,
                access, workspaceAccess, Mockito.mock(CalendarAudit.class), new ObjectMapper(),
                noDisclosure());
        CalendarEvent row = subjectRow(USER_A);

        EventView view = visible.project(AGENT_OWNER, row, null);

        assertNotNull(view, "metadata-only refusal must keep the row, not drop it");
        assertTrue(view.masked());
    }

    @Test
    void listMineSelectsThePartitionBranches() {
        Instant from = Instant.now().minusSeconds(60);
        Instant to = Instant.now().plusSeconds(3600);
        when(events.findVisibleToUser(USER_A, CalendarEvent.VIEW_SCHEDULE, to, from))
                .thenReturn(List.of(subjectRow(USER_A)));

        assertEquals(1, service.listMine(USER_A.toString(), null,
                CalendarEvent.VIEW_SCHEDULE, from, to).size());
        verify(events).findVisibleToUser(USER_A, CalendarEvent.VIEW_SCHEDULE, to, from);
    }

    @Test
    void listSubscribedProjectsOwnerMetadataAndDropsMemberRows() {
        Instant from = Instant.now().minusSeconds(60);
        Instant to = Instant.now().plusSeconds(3600);
        when(events.findSubscribedInCalendars(List.of(agentCalendar.getId()),
                CalendarEvent.VIEW_SCHEDULE, to, from))
                .thenReturn(List.of(subjectRow(USER_A), subjectRow(null)));
        when(access.resolveListed(any(), any())).thenReturn(
                new CalendarAccess.Decision(CalendarAccess.Group.MEMBER, false, true,
                        CalendarVisibility.ownerSettings(), false));
        CalendarIdentitySupport visible = new CalendarIdentitySupport(calendars, principals,
                access, workspaceAccess, Mockito.mock(CalendarAudit.class), new ObjectMapper(),
                noDisclosure());

        assertNull(visible.project(USER_B, subjectRow(USER_A), null));
        when(access.resolve(eq(AGENT_OWNER), eq(agentCalendar), any(), any()))
                .thenReturn(new CalendarAccess.Decision(CalendarAccess.Group.AGENT, true, false,
                        CalendarVisibility.fullForOwner(), false));
        assertNull(visible.project(AGENT_OWNER, subjectRow(USER_A), null).title());
    }

    @Test
    void occurrenceUniquenessIsPerSubjectPartition() {
        when(subjectContext.resolve(AGENT)).thenReturn(Optional.of(USER_A));
        when(subjectContext.isActingUserPartition(AGENT)).thenReturn(true);
        when(events.existsByCalendarPartition(agentCalendar.getId(), USER_A, "shared-key"))
                .thenReturn(true);

        CpApiException conflict = assertThrows(CpApiException.class,
                () -> service.proposeForAgent(AGENT, AGENT_OWNER, WORKSPACE,
                        input("shared-key")));

        assertEquals("CALENDAR_CONFLICT", conflict.getCode());
    }

    @Test
    void teamBusyOmitsOtherSubjects() {
        Instant from = Instant.now().minusSeconds(60);
        Instant to = Instant.now().plusSeconds(3600);
        CalendarEvent otherSubject = subjectRow(USER_B);
        otherSubject.setStatus(CalendarEvent.STATUS_ACCEPTED);
        CalendarEvent ownSubject = subjectRow(USER_A);
        ownSubject.setStatus(CalendarEvent.STATUS_ACCEPTED);
        when(events
                .findByWorkspaceIdAndViewKindAndStatusAndStartsAtLessThanAndEndsAtGreaterThanOrderByStartsAtAsc(
                        WORKSPACE, CalendarEvent.VIEW_SCHEDULE,
                        CalendarEvent.STATUS_ACCEPTED, to, from))
                .thenReturn(List.of(otherSubject, ownSubject));
        when(identity.busyVisible(any(), any())).thenReturn(true);

        CalendarEvent.BusyView busy = service.teamBusy(
                USER_A.toString(), WORKSPACE, from, to);

        assertEquals(1, busy.blocks().size());
        assertEquals(USER_A, busy.blocks().getFirst().ownerUserId());
    }

    private CalendarEvent captureSaved() {
        ArgumentCaptor<CalendarEvent> captor = ArgumentCaptor.forClass(CalendarEvent.class);
        verify(events).save(captor.capture());
        return captor.getValue();
    }

    private static CalendarSubject newCalendar() {
        CalendarSubject row = CalendarSubject.create();
        row.setOwnerPrincipalKind(CalendarSubject.OWNER_AGENT);
        row.setOwnerPrincipalId(AGENT);
        row.setWorkspaceId(WORKSPACE);
        row.setName("Agent calendar");
        row.setTimezone("UTC");
        row.setVisibilityDefault(CalendarVisibility.toJson(new ObjectMapper(),
                CalendarVisibility.defaultSettings()));
        row.setDefaultCalendar(true);
        return row;
    }

    private CalendarEvent subjectRow(UUID subject) {
        Instant startsAt = Instant.now().plusSeconds(600);
        CalendarEvent row = CalendarEvent.create();
        row.setCalendarId(agentCalendar.getId());
        row.setWorkspaceId(WORKSPACE);
        row.setOwnerUserId(AGENT_OWNER);
        row.setSubjectUserId(subject);
        row.setCreatorType(CalendarEvent.CREATOR_AGENT);
        row.setCreatedByAgentPrincipalId(AGENT);
        row.setViewKind(CalendarEvent.VIEW_SCHEDULE);
        row.setStatus(CalendarEvent.STATUS_PROPOSED);
        row.setTitle("A private plan");
        row.setDescription("Private body");
        row.setStartsAt(startsAt);
        row.setEndsAt(startsAt.plusSeconds(1800));
        row.setTimezone("UTC");
        row.setAvailability(CalendarEvent.AVAILABILITY_BUSY);
        row.setDisturbance(CalendarEvent.DISTURBANCE_ASYNC);
        row.setAgentQuestionPolicy(CalendarEvent.AGENT_QUESTIONS_BLOCKED);
        row.setOccurrenceKey("subject:" + (subject == null ? "null" : subject));
        return row;
    }

    private static EventInput input(String key) {
        Instant startsAt = Instant.now().plusSeconds(600);
        return new EventInput(CalendarEvent.VIEW_SCHEDULE, "subject proposal", null, startsAt,
                startsAt.plusSeconds(1800), "UTC", "busy", "async", "blocked", "workspace",
                key, null, null, List.of(), List.of(), null, false, null, null);
    }

    private static CalendarOwnerDisclosure noDisclosure() {
        return new CalendarOwnerDisclosure() {
            @Override
            public boolean mayReadOwnerContent(UUID owner, UUID agent, UUID subject,
                                               String eventId, String reason, String policy) {
                return false;
            }

            @Override
            public boolean mayListOwnerMetadata(UUID owner, UUID agent, UUID subject,
                                                String eventId) {
                return true;
            }
        };
    }
}
