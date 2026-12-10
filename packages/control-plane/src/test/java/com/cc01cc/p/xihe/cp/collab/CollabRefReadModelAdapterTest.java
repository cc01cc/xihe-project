package com.cc01cc.p.xihe.cp.collab;

import com.cc01cc.p.xihe.cp.calendar.CalendarEvent;
import com.cc01cc.p.xihe.cp.calendar.CalendarEventRepository;
import com.cc01cc.p.xihe.cp.collabaccess.CollabRefReadModelAdapter;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.CollabDecision;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceTaskRepository;
import com.cc01cc.p.xihe.cp.workspace.service.AnnouncementService;
import com.cc01cc.p.xihe.cp.workspace.service.DecisionService;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CollabRefReadModelAdapterTest {
    private final WorkspaceService workspaces = mock(WorkspaceService.class);
    private final WorkspaceTaskRepository tasks = mock(WorkspaceTaskRepository.class);
    private final CalendarEventRepository calendars = mock(CalendarEventRepository.class);
    private final AnnouncementService announcements = mock(AnnouncementService.class);
    private final DecisionService decisions = mock(DecisionService.class);
    private final CollabRefReadModelAdapter adapter = new CollabRefReadModelAdapter(
            workspaces, tasks, calendars, announcements, decisions);

    @Test
    void calendarBusyRequiresWorkspaceAcceptedScheduledNonFreeEvent() {
        UUID id = UUID.randomUUID();
        CalendarEvent event = CalendarEvent.create();
        event.setViewKind(CalendarEvent.VIEW_SCHEDULE);
        event.setStatus(CalendarEvent.STATUS_ACCEPTED);
        event.setAvailability(CalendarEvent.AVAILABILITY_BUSY);
        event.setOccurrenceKey("ref:" + id);
        when(calendars.findById(id)).thenReturn(Optional.of(event));

        CalendarEvent workspace = CalendarEvent.create();
        workspace.setViewKind(CalendarEvent.VIEW_SCHEDULE);
        workspace.setStatus(CalendarEvent.STATUS_ACCEPTED);
        workspace.setAvailability(CalendarEvent.AVAILABILITY_BUSY);
        workspace.setWorkspaceId(UUID.randomUUID());
        workspace.setOccurrenceKey("ref-workspace:" + id);
        when(calendars.findById(id)).thenReturn(Optional.of(workspace));

        assertTrue(adapter.findCalendar(id).orElseThrow().teamBusy());
        workspace.setAvailability(CalendarEvent.AVAILABILITY_FREE);
        assertFalse(adapter.findCalendar(id).orElseThrow().teamBusy());
        event.setAvailability(CalendarEvent.AVAILABILITY_BUSY);
        assertFalse(adapter.findCalendar(id).orElseThrow().teamBusy());
    }

    @Test
    void missingTargetsAreHiddenAndOtherFailuresPropagate() {
        UUID user = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        CpApiException missing = new CpApiException(HttpStatus.NOT_FOUND, "MISSING", "missing");
        CpApiException denied = new CpApiException(HttpStatus.FORBIDDEN, "DENIED", "denied");
        when(decisions.get(user, workspace, id)).thenThrow(missing);
        when(announcements.get(user, id)).thenThrow(missing).thenThrow(denied);

        assertTrue(adapter.findDecision(user, workspace, id).isEmpty());
        assertTrue(adapter.findAnnouncement(user, id).isEmpty());
        assertEquals(denied, assertThrows(CpApiException.class,
                () -> adapter.findAnnouncement(user, id)));
    }

    @Test
    void effectiveDecisionListKeepsProjectionAndRefsButDropsOtherStatuses() {
        UUID user = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        UUID effectiveId = UUID.randomUUID();
        UUID proposedId = UUID.randomUUID();
        Instant decidedAt = Instant.parse("2026-12-02T03:00:00Z");
        List<DecisionService.RefView> refs =
                List.of(new DecisionService.RefView("task", UUID.randomUUID().toString()));
        when(decisions.list(user, workspace, null)).thenReturn(List.of(
                decision(proposedId, workspace, CollabDecision.STATUS_PROPOSED, "project-x",
                        List.of(), decidedAt),
                decision(effectiveId, workspace, CollabDecision.STATUS_EFFECTIVE, "project-x",
                        refs, decidedAt)));

        List<CollabRefReadModel.Decision> rows =
                adapter.findEffectiveDecisions(user, workspace);

        assertEquals(1, rows.size());
        CollabRefReadModel.Decision row = rows.getFirst();
        assertEquals(effectiveId, row.id());
        assertEquals("project-x", row.projectKey());
        assertEquals(CollabDecision.STATUS_EFFECTIVE, row.status());
        assertEquals(decidedAt, row.decidedAt());
        assertEquals(1, row.refs().size());
        assertEquals("task", row.refs().getFirst().type());
        assertEquals(refs.getFirst().id(), row.refs().getFirst().id());
        verify(decisions).list(user, workspace, null);
    }

    private static DecisionService.DecisionView decision(
            UUID id, UUID workspace, String status, String projectKey,
            List<DecisionService.RefView> refs, Instant decidedAt) {
        return new DecisionService.DecisionView(id, workspace, projectKey,
                "Decision " + id, "Decision summary", status,
                CollabDecision.VISIBILITY_WORKSPACE, null, null, decidedAt, List.of(),
                null, null, refs, List.of(), List.of(), null, null, decidedAt, decidedAt,
                null, false, false);
    }
}
