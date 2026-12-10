package com.cc01cc.p.xihe.cp.policy.service;


import com.cc01cc.p.xihe.cp.policy.HookInvocation;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import com.cc01cc.p.xihe.cp.policy.HookVerdict;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** task-1912 directed readings: advice only, closed inputs and fail-closed ask. */
class GuardAdvisorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static HookInvocation invocation(String action, String payload) throws Exception {
        return new HookInvocation(action, MAPPER.readTree(payload), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    }

    private final ContextGuardAdvisor context = new ContextGuardAdvisor();
    private final ToolGuardAdvisor tool = new ToolGuardAdvisor();
    private final SkillGuardAdvisor skill = new SkillGuardAdvisor();

    @Test
    void registrySelectsOnlyTheAdvisorForItsAssembledEvent() throws Exception {
        HookAdvisorRegistry registry = new HookAdvisorRegistry(List.of(context, tool, skill));
        JsonNode hooks = MAPPER.readTree("""
                {"advisors":[{"kind":"context-guard","on":["run.context.assembled"]}]}
                """);

        assertEquals(List.of(context),
                registry.advisorsFor(hooks, ContextGuardAdvisor.CONTEXT_ASSEMBLED));
        assertTrue(registry.advisorsFor(hooks, ContextGuardAdvisor.TOOL_ASSEMBLED).isEmpty());
        assertEquals(1, registry.byKind(ContextGuardAdvisor.KIND).size());
        assertTrue(registry.byKind("unknown-guard").isEmpty());
    }

    @Test
    void contextGuardCompressesAtBudgetAndRetainsOtherwise() throws Exception {
        HookVerdict compressed = context.advise(invocation(
                ContextGuardAdvisor.CONTEXT_ASSEMBLED,
                """
                {"runId":"r1","sessionId":"s1","budgetUsed":850,"budgetLimit":1000,
                 "compressed":false,"sources":["workspace_tree"],"refs":["run:r1"]}
                """));
        assertEquals(HookVerdict.ALLOW, compressed.decision());
        assertTrue(compressed.reason().startsWith("compress"));

        HookVerdict retain = context.advise(invocation(
                ContextGuardAdvisor.CONTEXT_ASSEMBLED,
                """
                {"runId":"r2","sessionId":"s2","budgetUsed":200,"budgetLimit":1000,
                 "compressed":true,"sources":[],"refs":["run:r2"]}
                """));
        assertEquals(HookVerdict.ALLOW, retain.decision());
        assertTrue(retain.reason().startsWith("retain"));

        HookVerdict degrade = context.advise(invocation(
                ContextGuardAdvisor.CONTEXT_ASSEMBLED,
                """
                {"runId":"r3","sessionId":"s3","budgetUsed":1200,"budgetLimit":1000,
                 "compressed":true,"sources":[],"refs":["run:r3"]}
                """));
        assertEquals(HookVerdict.ALLOW, degrade.decision());
        assertTrue(degrade.reason().startsWith("degrade"));
    }

    @Test
    void contextGuardAsksOnMissingOrForeignInput() throws Exception {
        assertEquals(HookVerdict.ASK, context.advise(invocation(
                ContextGuardAdvisor.CONTEXT_ASSEMBLED,
                """
                {"runId":"r1","sessionId":"s1","budgetUsed":0,"budgetLimit":0,
                 "compressed":false,"sources":[],"refs":[]}
                """)).decision());
        assertEquals(HookVerdict.ASK, context.advise(invocation(
                ContextGuardAdvisor.TOOL_ASSEMBLED,
                """
                {"runId":"r1","sessionId":"s1","budgetUsed":10,"budgetLimit":100,
                 "compressed":false,"sources":[],"refs":[]}
                """)).decision());
    }

    @Test
    void toolGuardNarrowsOutsideTheAllowListAndReordersRepeatedCalls() throws Exception {
        HookVerdict narrow = tool.advise(invocation(
                ContextGuardAdvisor.TOOL_ASSEMBLED,
                """
                {"runId":"r1","sessionId":"s1","toolMode":"workspace",
                 "taskSummary":"write a file","availableTools":["write_file","delete_file"],
                 "allowedTools":["write_file"],"callHistory":[],"refs":["run:r1"]}
                """));
        assertEquals(HookVerdict.ALLOW, narrow.decision());
        assertTrue(narrow.reason().startsWith("narrow"));

        HookVerdict reorder = tool.advise(invocation(
                ContextGuardAdvisor.TOOL_ASSEMBLED,
                """
                {"runId":"r2","sessionId":"s2","toolMode":"workspace",
                 "taskSummary":"read twice","availableTools":["read_file"],
                 "allowedTools":["read_file"],"callHistory":["read_file","read_file"],
                 "refs":["run:r2"]}
                """));
        assertEquals(HookVerdict.ALLOW, reorder.decision());
        assertTrue(reorder.reason().startsWith("reorder"));
    }

    @Test
    void toolGuardAsksOnInvalidModeAndMissingFields() throws Exception {
        assertEquals(HookVerdict.ASK, tool.advise(invocation(
                ContextGuardAdvisor.TOOL_ASSEMBLED,
                """
                {"runId":"r1","sessionId":"s1","toolMode":"full",
                 "taskSummary":"x","availableTools":[],"allowedTools":[],
                 "callHistory":[],"refs":[]}
                """)).decision());
        assertEquals(HookVerdict.ASK, tool.advise(invocation(
                ContextGuardAdvisor.TOOL_ASSEMBLED,
                """
                {"runId":"r1","sessionId":"s1","toolMode":"workspace",
                 "availableTools":[],"allowedTools":[],"callHistory":[],"refs":[]}
                """)).decision());
    }

    @Test
    void skillGuardRecommendsWhenEmptyAndReordersAfterHits() throws Exception {
        HookVerdict recommend = skill.advise(invocation(
                ContextGuardAdvisor.SKILL_ASSEMBLED,
                """
                {"runId":"r1","sessionId":"s1","taskSummary":"triage",
                 "boundSkills":[],"hitRecords":[],"refs":["run:r1"]}
                """));
        assertEquals(HookVerdict.ALLOW, recommend.decision());
        assertTrue(recommend.reason().startsWith("recommend"));

        HookVerdict reorder = skill.advise(invocation(
                ContextGuardAdvisor.SKILL_ASSEMBLED,
                """
                {"runId":"r2","sessionId":"s2","taskSummary":"triage",
                 "boundSkills":["alpha"],"hitRecords":["alpha"],
                 "refs":["run:r2"]}
                """));
        assertEquals(HookVerdict.ALLOW, reorder.decision());
        assertTrue(reorder.reason().startsWith("reorder"));
    }

    @Test
    void skillGuardAsksOnForeignEventAndMissingTaskSummary() throws Exception {
        assertEquals(HookVerdict.ASK, skill.advise(invocation(
                ContextGuardAdvisor.SKILL_ASSEMBLED,
                """
                {"runId":"r1","sessionId":"s1","boundSkills":[],"hitRecords":[],"refs":[]}
                """)).decision());
        assertEquals(HookVerdict.ASK, skill.advise(invocation(
                ContextGuardAdvisor.CONTEXT_ASSEMBLED,
                """
                {"runId":"r1","sessionId":"s1","taskSummary":"x",
                 "boundSkills":[],"hitRecords":[],"refs":[]}
                """)).decision());
    }

    @Test
    void everyAdvisorReturnsPresentationOnlyAllowOrAsk() throws Exception {
        List<HookVerdict> verdicts = List.of(
                context.advise(invocation(ContextGuardAdvisor.CONTEXT_ASSEMBLED,
                        """
                        {"runId":"r1","sessionId":"s1","budgetUsed":10,"budgetLimit":100,
                         "compressed":false,"sources":[],"refs":[]}
                        """)),
                tool.advise(invocation(ContextGuardAdvisor.TOOL_ASSEMBLED,
                        """
                        {"runId":"r1","sessionId":"s1","toolMode":"none",
                         "taskSummary":"x","availableTools":[],"allowedTools":[],
                         "callHistory":[],"refs":[]}
                        """)),
                skill.advise(invocation(ContextGuardAdvisor.SKILL_ASSEMBLED,
                        """
                        {"runId":"r1","sessionId":"s1","taskSummary":"x",
                         "boundSkills":["alpha"],"hitRecords":[],"refs":[]}
                        """)));
        assertTrue(verdicts.stream().allMatch(value ->
                HookVerdict.ALLOW.equals(value.decision()) || HookVerdict.ASK.equals(value.decision())));
    }
}
