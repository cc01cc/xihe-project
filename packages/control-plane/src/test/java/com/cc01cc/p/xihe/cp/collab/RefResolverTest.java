package com.cc01cc.p.xihe.cp.collab;

import com.cc01cc.p.xihe.cp.entity.CollabDecision;
import com.cc01cc.p.xihe.cp.service.DecisionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RefResolverTest {

    private static final UUID WORKSPACE =
            UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ACTOR =
            UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID DECISION =
            UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID SECOND_DECISION =
            UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final UUID TASK =
            UUID.fromString("55555555-5555-5555-5555-555555555555");

    private final RefVisibility visibility = Mockito.mock(RefVisibility.class);
    private final DecisionService decisions = Mockito.mock(DecisionService.class);
    private final NamedParameterJdbcTemplate jdbc =
            Mockito.mock(NamedParameterJdbcTemplate.class);
    private final RefResolver resolver =
            new RefResolver(visibility, decisions, jdbc, new ObjectMapper());

    @Test
    void resolveDeduplicatesRefsAndUsesTheServerProvidedHref() {
        RefVisibility.Actor actor =
                new RefVisibility.Actor(ACTOR, RefVisibility.ActorKind.HUMAN, ACTOR);
        RefVisibility.RefKey key =
                new RefVisibility.RefKey("decision", DECISION.toString());
        RefVisibility.Target target = new RefVisibility.Target(
                "decision", DECISION, "Decision title", "summary", "effective",
                "workspace", false);
        when(visibility.human(ACTOR, WORKSPACE)).thenReturn(actor);
        when(visibility.supports("decision")).thenReturn(true);
        when(visibility.resolve(actor, WORKSPACE, key)).thenReturn(Optional.of(target));

        List<RefResolver.ResolvedRef> result = resolver.resolveForHuman(
                ACTOR, WORKSPACE, List.of(key, key), false);

        assertEquals(1, result.size());
        assertEquals("/workspace/" + WORKSPACE + "/decisions?decisionId=" + DECISION,
                result.getFirst().href());
        assertTrue(result.getFirst().backlinks().isEmpty());
    }

    @Test
    void resolveOmitsEveryTargetTheVisibilityGateRejects() {
        RefVisibility.Actor actor =
                new RefVisibility.Actor(ACTOR, RefVisibility.ActorKind.HUMAN, ACTOR);
        RefVisibility.RefKey key =
                new RefVisibility.RefKey("decision", DECISION.toString());
        when(visibility.human(ACTOR, WORKSPACE)).thenReturn(actor);
        when(visibility.supports("decision")).thenReturn(true);
        when(visibility.resolve(actor, WORKSPACE, key)).thenReturn(Optional.empty());

        List<RefResolver.ResolvedRef> result = resolver.resolveForHuman(
                ACTOR, WORKSPACE, List.of(key), false);

        assertTrue(result.isEmpty());
    }

    @Test
    void decisionContextFiltersEffectiveProjectAndResolvesItsRefsOnce() {
        RefVisibility.Actor actor =
                new RefVisibility.Actor(ACTOR, RefVisibility.ActorKind.HUMAN, ACTOR);
        when(visibility.human(ACTOR, WORKSPACE)).thenReturn(actor);
        when(visibility.supports("task")).thenReturn(true);
        when(visibility.allowsEdge("decision", "task")).thenReturn(true);
        when(visibility.resolve(eq(actor), eq(WORKSPACE),
                eq(new RefVisibility.RefKey("task", TASK.toString()))))
                .thenReturn(Optional.of(new RefVisibility.Target(
                        "task", TASK, "TASK-7 Ship it", "", "in_progress",
                        "workspace", false)));
        DecisionService.DecisionView proposed = decision(
                SECOND_DECISION, CollabDecision.STATUS_PROPOSED, "project-x", List.of());
        DecisionService.DecisionView effective = decision(
                DECISION, CollabDecision.STATUS_EFFECTIVE, "project-x",
                List.of(new DecisionService.RefView("task", TASK.toString()),
                        new DecisionService.RefView("session", TASK.toString())));
        DecisionService.DecisionView otherProject = decision(
                UUID.fromString("66666666-6666-6666-6666-666666666666"),
                CollabDecision.STATUS_EFFECTIVE, "project-y", List.of());
        DecisionService.DecisionView superseded = decision(
                UUID.fromString("77777777-7777-7777-7777-777777777777"),
                CollabDecision.STATUS_SUPERSEDED, "project-x", List.of());
        when(decisions.list(ACTOR, WORKSPACE, null))
                .thenReturn(List.of(proposed, effective, otherProject, superseded));

        List<RefResolver.DecisionContext> result =
                resolver.decisionContextForHuman(ACTOR, WORKSPACE, "project-x");

        assertEquals(1, result.size());
        assertEquals(DECISION, result.getFirst().id());
        assertEquals(1, result.getFirst().links().size());
        assertEquals("TASK-7 Ship it", result.getFirst().links().getFirst().title());
        verify(decisions).list(ACTOR, WORKSPACE, null);
        verify(visibility, times(1)).resolve(any(), any(), any());
    }

    private static DecisionService.DecisionView decision(
            UUID id, String status, String projectKey, List<DecisionService.RefView> refs) {
        Instant now = Instant.parse("2026-12-01T00:00:00Z");
        return new DecisionService.DecisionView(id, WORKSPACE, projectKey,
                "Decision " + id, "Decision summary", status,
                CollabDecision.VISIBILITY_WORKSPACE, ACTOR, "human", now, List.of(),
                null, null, refs, List.of(), List.of(), ACTOR, "human", now, now,
                null, false, false);
    }
}
