package com.cc01cc.p.xihe.cp.collab;

import tools.jackson.databind.ObjectMapper;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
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
    private static final UUID TASK =
            UUID.fromString("55555555-5555-5555-5555-555555555555");

    private final RefVisibility visibility = Mockito.mock(RefVisibility.class);
    private final CollabRefReadModel readModel = Mockito.mock(CollabRefReadModel.class);
    private final NamedParameterJdbcTemplate jdbc =
            Mockito.mock(NamedParameterJdbcTemplate.class);
    private final RefResolver resolver =
            new RefResolver(visibility, readModel, jdbc, new ObjectMapper());

    @Test
    void resolveDeduplicatesRefsAndReturnsAStructuredEntityRef() {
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
        assertEquals("decision", result.getFirst().type());
        assertEquals(DECISION.toString(), result.getFirst().id());
        assertEquals(WORKSPACE, result.getFirst().workspaceId());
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
    void decisionContextFiltersProjectAndResolvesItsRefsOnce() {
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
        CollabRefReadModel.Decision effective = decision(
                DECISION, "project-x",
                List.of(new CollabRefReadModel.DecisionRef("task", TASK.toString()),
                        new CollabRefReadModel.DecisionRef("session", TASK.toString())));
        CollabRefReadModel.Decision otherProject = decision(
                UUID.fromString("66666666-6666-6666-6666-666666666666"),
                "project-y", List.of());
        when(readModel.findEffectiveDecisions(ACTOR, WORKSPACE))
                .thenReturn(List.of(effective, otherProject));

        List<RefResolver.DecisionContext> result =
                resolver.decisionContextForHuman(ACTOR, WORKSPACE, "project-x");

        assertEquals(1, result.size());
        assertEquals(DECISION, result.getFirst().id());
        assertEquals(WORKSPACE, result.getFirst().workspaceId());
        assertEquals(1, result.getFirst().links().size());
        assertEquals("TASK-7 Ship it", result.getFirst().links().getFirst().title());
        assertEquals(WORKSPACE, result.getFirst().links().getFirst().workspaceId());
        verify(readModel).findEffectiveDecisions(ACTOR, WORKSPACE);
        verify(visibility, times(1)).resolve(any(), any(), any());
    }

    @Test
    void doesNotDependOnWorkspaceDecisionImplementation() {
        JavaClasses production = new ClassFileImporter()
                .withImportOption(location -> !location.contains("test-classes"))
                .importPackages("com.cc01cc.p.xihe.cp");

        noClasses().that().haveFullyQualifiedName(
                        "com.cc01cc.p.xihe.cp.collab.RefResolver")
                .should().dependOnClassesThat().haveFullyQualifiedName(
                        "com.cc01cc.p.xihe.cp.workspace.service.DecisionService")
                .orShould().dependOnClassesThat().haveFullyQualifiedName(
                        "com.cc01cc.p.xihe.cp.workspace.entity.CollabDecision")
                .check(production);
    }

    private static CollabRefReadModel.Decision decision(
            UUID id, String projectKey, List<CollabRefReadModel.DecisionRef> refs) {
        Instant now = Instant.parse("2026-12-01T00:00:00Z");
        return new CollabRefReadModel.Decision(id, "Decision " + id, "Decision summary",
                projectKey, "effective", "workspace", now, refs);
    }
}
