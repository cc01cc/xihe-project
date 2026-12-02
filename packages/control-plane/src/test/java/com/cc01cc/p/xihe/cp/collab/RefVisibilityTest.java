package com.cc01cc.p.xihe.cp.collab;

import com.cc01cc.p.xihe.cp.calendar.CalendarEvent;
import com.cc01cc.p.xihe.cp.calendar.CalendarEventRepository;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.entity.CollabDecision;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.repository.GrantPresetBindingRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceTaskRepository;
import com.cc01cc.p.xihe.cp.service.AnnouncementService;
import com.cc01cc.p.xihe.cp.service.DecisionService;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RefVisibilityTest {

    private static final UUID WORKSPACE =
            UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ACTOR =
            UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID OTHER =
            UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID DECISION =
            UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final UUID EVENT =
            UUID.fromString("55555555-5555-5555-5555-555555555555");
    private static final UUID PRINCIPAL =
            UUID.fromString("66666666-6666-6666-6666-666666666666");

    private final WorkspaceService workspaces = Mockito.mock(WorkspaceService.class);
    private final WorkspaceTaskRepository tasks = Mockito.mock(WorkspaceTaskRepository.class);
    private final CalendarEventRepository calendars =
            Mockito.mock(CalendarEventRepository.class);
    private final AnnouncementService announcements = Mockito.mock(AnnouncementService.class);
    private final DecisionService decisions = Mockito.mock(DecisionService.class);
    private final AgentPrincipalRepository agents =
            Mockito.mock(AgentPrincipalRepository.class);
    private final GrantPresetBindingRepository bindings =
            Mockito.mock(GrantPresetBindingRepository.class);

    private final RefVisibility visibility = new RefVisibility(
            workspaces, tasks, calendars, announcements, decisions, agents, bindings);

    @Test
    void onlyTheFourCollaborationEdgesAreAllowed() {
        assertTrue(visibility.allowsEdge("task", "decision"));
        assertTrue(visibility.allowsEdge("announcement", "calendar"));
        assertTrue(visibility.allowsEdge("decision", "task"));
        assertFalse(visibility.allowsEdge("task", "announcement"));
        assertFalse(visibility.allowsEdge("calendar", "decision"));
    }

    @Test
    void missingAndForbiddenPrivateDecisionsBothResolveToEmpty() {
        CpApiException notFound = new CpApiException(HttpStatus.NOT_FOUND,
                "DECISION_NOT_FOUND", "Decision not found");
        when(decisions.get(ACTOR, WORKSPACE, DECISION)).thenThrow(notFound);
        when(decisions.get(ACTOR, WORKSPACE, OTHER)).thenThrow(notFound);
        RefVisibility.Actor actor =
                new RefVisibility.Actor(ACTOR, RefVisibility.ActorKind.HUMAN, ACTOR);

        Optional<RefVisibility.Target> hidden = visibility.resolve(actor, WORKSPACE,
                new RefVisibility.RefKey("decision", DECISION.toString()));
        Optional<RefVisibility.Target> absent = visibility.resolve(actor, WORKSPACE,
                new RefVisibility.RefKey("decision", OTHER.toString()));

        assertTrue(hidden.isEmpty());
        assertTrue(absent.isEmpty());
    }

    @Test
    void visibleDecisionReturnsOnlyTheServerProjection() {
        when(decisions.get(ACTOR, WORKSPACE, DECISION))
                .thenReturn(decision(CollabDecision.STATUS_EFFECTIVE,
                        CollabDecision.VISIBILITY_WORKSPACE, "Ship the workspace task ledger"));
        RefVisibility.Actor actor =
                new RefVisibility.Actor(ACTOR, RefVisibility.ActorKind.HUMAN, ACTOR);

        RefVisibility.Target target = visibility.resolve(actor, WORKSPACE,
                new RefVisibility.RefKey("decision", DECISION.toString())).orElseThrow();

        assertEquals("decision", target.type());
        assertEquals("Ship the workspace task ledger", target.title());
        assertEquals("effective", target.status());
    }

    @Test
    void anotherUsersPrivateCalendarIsHiddenButAcceptedTeamBusyIsMasked() {
        CalendarEvent event = CalendarEvent.create();
        event.setWorkspaceId(WORKSPACE);
        event.setOwnerUserId(OTHER);
        event.setViewKind(CalendarEvent.VIEW_SCHEDULE);
        event.setStatus(CalendarEvent.STATUS_ACCEPTED);
        event.setAvailability(CalendarEvent.AVAILABILITY_BUSY);
        event.setVisibility(CalendarEvent.VISIBILITY_PRIVATE);
        event.setTitle("Private customer escalation");
        event.setStartsAt(Instant.parse("2026-12-01T09:00:00Z"));
        event.setEndsAt(Instant.parse("2026-12-01T10:00:00Z"));
        when(calendars.findById(EVENT)).thenReturn(Optional.of(event));
        RefVisibility.Actor actor =
                new RefVisibility.Actor(ACTOR, RefVisibility.ActorKind.HUMAN, ACTOR);

        Optional<RefVisibility.Target> hidden = visibility.resolve(actor, WORKSPACE,
                new RefVisibility.RefKey("calendar", EVENT.toString()));
        event.setVisibility(CalendarEvent.VISIBILITY_WORKSPACE);
        Optional<RefVisibility.Target> busy = visibility.resolve(actor, WORKSPACE,
                new RefVisibility.RefKey("calendar", EVENT.toString()));

        assertTrue(hidden.isEmpty());
        assertTrue(busy.orElseThrow().masked());
        assertEquals("Busy", busy.orElseThrow().title());
        assertTrue(!busy.orElseThrow().title().contains("customer"));
    }

    @Test
    void agentMustBeBoundToTheTargetWorkspace() {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setId(PRINCIPAL);
        principal.setCreatedByUserId(ACTOR.toString());
        when(agents.findById(PRINCIPAL)).thenReturn(Optional.of(principal));
        when(bindings.existsBySubjectTypeAndSubjectIdAndScopeTypeAndScopeId(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, PRINCIPAL, "workspace", WORKSPACE))
                .thenReturn(false);

        CpApiException failure = assertThrows(CpApiException.class,
                () -> visibility.agent(PRINCIPAL, WORKSPACE));

        assertEquals(HttpStatus.FORBIDDEN, failure.getStatus());
        assertEquals("REF_ACTOR_UNBOUND", failure.getCode());
        verify(workspaces, never()).requireAccessibleWorkspace(
                WORKSPACE.toString(), ACTOR.toString());
    }

    private static DecisionService.DecisionView decision(String status, String view,
                                                         String title) {
        Instant now = Instant.parse("2026-12-01T00:00:00Z");
        return new DecisionService.DecisionView(DECISION, WORKSPACE, "project-x", title,
                "Decision summary", status, view, ACTOR, "human", now, List.of(), null,
                null, List.of(), List.of(), List.of(), ACTOR, "human", now, now, null,
                false, false);
    }
}
