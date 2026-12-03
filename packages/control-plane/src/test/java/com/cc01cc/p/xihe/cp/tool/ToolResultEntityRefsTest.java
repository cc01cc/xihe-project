package com.cc01cc.p.xihe.cp.tool;

import com.cc01cc.p.xihe.cp.chat.TeamTaskService;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ToolResultEntityRefsTest {

    private static final String WORKSPACE = "11111111-1111-1111-1111-111111111111";
    private static final String TASK = "22222222-2222-2222-2222-222222222222";
    private static final String DECISION = "33333333-3333-3333-3333-333333333333";
    private static final String EVENT = "44444444-4444-4444-4444-444444444444";
    private static final String SESSION = "55555555-5555-5555-5555-555555555555";
    private static final String RUN = "66666666-6666-6666-6666-666666666666";

    @Test
    void teamTaskViewUsesItsRealWireProjection() {
        Map<String, Object> output = new TeamTaskService.TeamTaskView(
                TASK, SESSION, 42L, 3L, "Fix login", "body", "in_progress", true,
                SESSION, "Curie", List.of(), List.of(), SESSION,
                Instant.parse("2026-12-04T00:00:00Z"),
                Instant.parse("2026-12-04T01:00:00Z")).toWire();

        assertThat(ToolResultEntityRefs.extract("team_task_get", output, WORKSPACE))
                .containsExactly(
                        new ToolEntityRef("task", TASK, WORKSPACE, "Fix login"),
                        new ToolEntityRef("session", SESSION, WORKSPACE, null));
    }

    @Test
    void teamTaskListAndSpawnShapesProduceDeduplicatedRefs() {
        Map<String, Object> task = new TeamTaskService.TeamTaskView(
                TASK, SESSION, 1L, 1L, "Review", null, "pending", true,
                null, null, List.of(), List.of(), SESSION,
                Instant.EPOCH, Instant.EPOCH).toWire();
        Map<String, Object> spawn = Map.of(
                "sessionId", SESSION,
                "runId", RUN,
                "principalId", "77777777-7777-7777-7777-777777777777",
                "workspaceId", WORKSPACE);

        assertThat(ToolResultEntityRefs.extract(
                "team_task_list", Map.of("tasks", List.of(task)), WORKSPACE))
                .extracting(ToolEntityRef::kind, ToolEntityRef::id)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("task", TASK));
        assertThat(ToolResultEntityRefs.extract("spawn_agent", spawn, null))
                .containsExactly(
                        new ToolEntityRef("session", SESSION, WORKSPACE, null),
                        new ToolEntityRef("run", RUN, WORKSPACE, null));
    }

    @Test
    void decisionAndCalendarRealViewFieldsAreCovered() {
        Map<String, Object> decision = new LinkedHashMap<>();
        decision.put("id", DECISION);
        decision.put("workspaceId", WORKSPACE);
        decision.put("title", "Choose storage");
        decision.put("status", "effective");

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", EVENT);
        event.put("workspaceId", WORKSPACE);
        event.put("title", "Planning");
        event.put("view", "schedule");
        event.put("status", "proposed");
        event.put("actualSource", "agent_reported");

        assertThat(ToolResultEntityRefs.extract("decision_get", decision, WORKSPACE))
                .containsExactly(new ToolEntityRef("decision", DECISION, WORKSPACE, "Choose storage"));
        assertThat(ToolResultEntityRefs.extract("calendar_event_get", event, WORKSPACE))
                .containsExactly(new ToolEntityRef("calendar", EVENT, WORKSPACE, "Planning"));
    }

    @Test
    void nestedCalendarAliasesAndLongLabelsUseTheAgentRules() {
        Map<String, Object> event = Map.of(
                "calendarEventId", EVENT,
                "workspaceId", WORKSPACE,
                "title", "x".repeat(250));

        assertThat(ToolResultEntityRefs.extract(
                "calendar_event_get", Map.of("calendarEvent", event), null))
                .containsExactly(new ToolEntityRef("calendar", EVENT, WORKSPACE, "x".repeat(200)));
    }

    @Test
    void explicitRefsDropUnknownKindsAndUnsafeValuesWithoutBreakingRefs() {
        Map<String, Object> output = new java.util.LinkedHashMap<>();
        output.put("refs", 7);
        output.put("entityRefs", List.of(
                Map.of("kind", "task", "id", TASK, "workspaceId", WORKSPACE, "label",
                        "Fix login"),
                Map.of("kind", "file", "id", "src/secret.ts"),
                Map.of("kind", "decision", "id", "https://example.invalid"),
                Map.of("kind", "run", "id", RUN, "label", "https://example.invalid")));

        Map<String, Object> enriched = ToolResultEntityRefs.enrich("team_task_get", output, null);

        assertThat((List<?>) output.get("entityRefs")).hasSize(4);
        assertThat(enriched.get("refs")).isEqualTo(7);
        assertThat(enriched.get("entityRefs")).isEqualTo(List.of(
                Map.of("kind", "task", "id", TASK, "workspaceId", WORKSPACE,
                        "label", "Fix login"),
                Map.of("kind", "run", "id", RUN)));
    }

    @Test
    void duplicateRefsKeepFirstOccurrenceAndTargetKindsStayClosed() {
        List<ToolEntityRef> refs = ToolResultEntityRefs.extract(
                "spawn_agent",
                Map.of("sessionId", SESSION, "runId", RUN, "workspaceId", WORKSPACE),
                WORKSPACE);

        assertThat(refs).extracting(ToolEntityRef::kind)
                .containsExactly("session", "run")
                .doesNotContain("principal", "workspace");
    }
}
