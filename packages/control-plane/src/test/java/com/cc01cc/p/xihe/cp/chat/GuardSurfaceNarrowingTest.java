package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.policy.service.ContextGuardAdvisor;
import com.cc01cc.p.xihe.cp.policy.service.SkillGuardAdvisor;
import com.cc01cc.p.xihe.cp.policy.service.ToolGuardAdvisor;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** task-1912 requirement 5: an apply may only narrow, never add a tool, skill or budget. */
class GuardSurfaceNarrowingTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ObjectNode doc(String json) throws Exception {
        return (ObjectNode) MAPPER.readTree(json);
    }

    @Test
    void toolNarrowKeepsOnlyTheAllowListedTools() throws Exception {
        ObjectNode before = doc("""
                {"toolMode":"workspace","taskSummary":"write",
                 "availableTools":["write_file","delete_file","read_file"],
                 "allowedTools":["write_file","read_file"]}
                """);

        GuardSurfaceNarrowing.Decision decision = GuardSurfaceNarrowing.decide(
                GuardSurfaceNarrowing.SURFACE_TOOL, ToolGuardAdvisor.KIND, "narrow", before, MAPPER);

        assertTrue(decision.accepted());
        assertEquals("tool_surface_narrowed", decision.reason());
        assertEquals(2, decision.after().path("availableTools").size());
        assertFalse(decision.after().path("availableTools").toString().contains("delete_file"));
        assertEquals("workspace", decision.after().path("toolMode").asText());
    }

    @Test
    void toolApplyRefusesWhenTheAllowListAlreadyCoversEverything() throws Exception {
        ObjectNode before = doc("""
                {"toolMode":"workspace","taskSummary":"x",
                 "availableTools":["read_file"],"allowedTools":["read_file"]}
                """);

        GuardSurfaceNarrowing.Decision decision = GuardSurfaceNarrowing.decide(
                GuardSurfaceNarrowing.SURFACE_TOOL, ToolGuardAdvisor.KIND, "narrow", before, MAPPER);

        assertFalse(decision.accepted());
        assertEquals("already_narrow", decision.reason());
        assertNull(decision.after());
    }

    @Test
    void toolApplyRefusesAWideningRecommendationAndAForeignAdvisor() throws Exception {
        ObjectNode before = doc("""
                {"toolMode":"none","taskSummary":"x",
                 "availableTools":["read_file"],"allowedTools":[]}
                """);

        assertFalse(GuardSurfaceNarrowing.decide(
                GuardSurfaceNarrowing.SURFACE_TOOL, ToolGuardAdvisor.KIND, "retain", before,
                MAPPER).accepted());
        assertFalse(GuardSurfaceNarrowing.decide(
                GuardSurfaceNarrowing.SURFACE_TOOL, SkillGuardAdvisor.KIND, "narrow", before,
                MAPPER).accepted());
        assertFalse(GuardSurfaceNarrowing.decide(
                GuardSurfaceNarrowing.SURFACE_TOOL, "unknown-guard", "narrow", before,
                MAPPER).accepted());
    }

    @Test
    void skillNarrowDropsRepeatedSkillsAndNeverAddsOne() throws Exception {
        ObjectNode before = doc("""
                {"taskSummary":"triage","boundSkills":["alpha","beta"],"hitRecords":["beta"]}
                """);

        GuardSurfaceNarrowing.Decision decision = GuardSurfaceNarrowing.decide(
                GuardSurfaceNarrowing.SURFACE_SKILL, SkillGuardAdvisor.KIND, "reorder", before,
                MAPPER);

        assertTrue(decision.accepted());
        assertEquals(1, decision.after().path("boundSkills").size());
        assertEquals("alpha", decision.after().path("boundSkills").get(0).asText());
    }

    @Test
    void skillApplyRefusesWhenNoHitRepeats() throws Exception {
        ObjectNode before = doc("""
                {"taskSummary":"triage","boundSkills":["alpha"],"hitRecords":[]}
                """);

        GuardSurfaceNarrowing.Decision decision = GuardSurfaceNarrowing.decide(
                GuardSurfaceNarrowing.SURFACE_SKILL, SkillGuardAdvisor.KIND, "recommend", before,
                MAPPER);

        assertFalse(decision.accepted());
        assertEquals("already_narrow", decision.reason());
    }

    @Test
    void contextNarrowKeepsTheBudgetLimitAndOnlyDropsUnreferencedSources() throws Exception {
        ObjectNode before = doc("""
                {"budgetUsed":850,"budgetLimit":1000,"compressed":false,
                 "sources":["workspace_tree","memory"],"refs":["context-source:workspace_tree"]}
                """);

        GuardSurfaceNarrowing.Decision decision = GuardSurfaceNarrowing.decide(
                GuardSurfaceNarrowing.SURFACE_CONTEXT, ContextGuardAdvisor.KIND, "compress",
                before, MAPPER);

        assertTrue(decision.accepted());
        assertEquals(1000, decision.after().path("budgetLimit").asInt());
        assertEquals(1, decision.after().path("sources").size());
        assertEquals("workspace_tree", decision.after().path("sources").get(0).asText());
    }

    @Test
    void contextApplyRefusesAMissingBudgetLimit() throws Exception {
        ObjectNode before = doc("""
                {"budgetUsed":10,"budgetLimit":0,"compressed":false,
                 "sources":["workspace_tree"],"refs":[]}
                """);

        GuardSurfaceNarrowing.Decision decision = GuardSurfaceNarrowing.decide(
                GuardSurfaceNarrowing.SURFACE_CONTEXT, ContextGuardAdvisor.KIND, "compress",
                before, MAPPER);

        assertFalse(decision.accepted());
    }

    @Test
    void malformedDocumentRefusesWithoutThrowing() throws Exception {
        ObjectNode before = doc("""
                {"toolMode":"workspace","availableTools":"not-an-array","allowedTools":[]}
                """);

        GuardSurfaceNarrowing.Decision decision = GuardSurfaceNarrowing.decide(
                GuardSurfaceNarrowing.SURFACE_TOOL, ToolGuardAdvisor.KIND, "narrow", before,
                MAPPER);

        assertFalse(decision.accepted());
        assertEquals("document_unreadable", decision.reason());
    }

    @Test
    void surfaceMappingCoversExactlyTheThreeAssembledEvents() {
        assertEquals(GuardSurfaceNarrowing.SURFACE_CONTEXT,
                GuardSurfaceNarrowing.surfaceOf("run.context.assembled"));
        assertEquals(GuardSurfaceNarrowing.SURFACE_TOOL,
                GuardSurfaceNarrowing.surfaceOf("tool.surface.assembled"));
        assertEquals(GuardSurfaceNarrowing.SURFACE_SKILL,
                GuardSurfaceNarrowing.surfaceOf("skill.surface.assembled"));
        assertNull(GuardSurfaceNarrowing.surfaceOf("approval.requested"));
    }
}
