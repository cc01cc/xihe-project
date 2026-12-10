package com.cc01cc.p.xihe.cp.collab;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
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

    private final CollabRefReadModel readModel = Mockito.mock(CollabRefReadModel.class);
    private final AgentPrincipalRepository agents =
            Mockito.mock(AgentPrincipalRepository.class);
    private final GrantPresetBindingRepository bindings =
            Mockito.mock(GrantPresetBindingRepository.class);

    private final RefVisibility visibility = new RefVisibility(
            readModel, agents, bindings);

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
        when(readModel.findDecision(ACTOR, WORKSPACE, DECISION)).thenReturn(Optional.empty());
        when(readModel.findDecision(ACTOR, WORKSPACE, OTHER)).thenReturn(Optional.empty());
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
        when(readModel.findDecision(ACTOR, WORKSPACE, DECISION))
                .thenReturn(Optional.of(new CollabRefReadModel.Decision(DECISION,
                        "Ship the workspace task record", "Decision summary", null,
                        "effective", "workspace", null, List.of())));
        RefVisibility.Actor actor =
                new RefVisibility.Actor(ACTOR, RefVisibility.ActorKind.HUMAN, ACTOR);

        RefVisibility.Target target = visibility.resolve(actor, WORKSPACE,
                new RefVisibility.RefKey("decision", DECISION.toString())).orElseThrow();

        assertEquals("decision", target.type());
        assertEquals("Ship the workspace task record", target.title());
        assertEquals("effective", target.status());
    }

    @Test
    void anotherUsersPrivateCalendarIsHiddenButAcceptedTeamBusyIsMasked() {
        Instant start = Instant.parse("2026-12-01T09:00:00Z");
        Instant end = Instant.parse("2026-12-01T10:00:00Z");
        CollabRefReadModel.Calendar privateEvent = new CollabRefReadModel.Calendar(EVENT,
                WORKSPACE, OTHER, "Private customer escalation", start, end,
                "schedule", "accepted", "private", false);
        CollabRefReadModel.Calendar teamEvent = new CollabRefReadModel.Calendar(EVENT,
                WORKSPACE, OTHER, "Private customer escalation", start, end,
                "schedule", "accepted", "workspace", true);
        when(readModel.findCalendar(EVENT))
                .thenReturn(Optional.of(privateEvent), Optional.of(teamEvent));
        RefVisibility.Actor actor =
                new RefVisibility.Actor(ACTOR, RefVisibility.ActorKind.HUMAN, ACTOR);

        Optional<RefVisibility.Target> hidden = visibility.resolve(actor, WORKSPACE,
                new RefVisibility.RefKey("calendar", EVENT.toString()));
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
        verify(readModel, never()).requireWorkspaceAccess(WORKSPACE, ACTOR);
    }

}
