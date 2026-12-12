package com.cc01cc.p.xihe.cp.policy;

import org.junit.jupiter.api.Test;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentExecPresetAtomsTest {
    private static final Map<String, Set<String>> EXPECTED = expected();
    private static Map<String, Set<String>> expected() {
        Map<String, Set<String>> table = new LinkedHashMap<>();
        table.put(SystemGrantPresetCatalog.AGENT_USER, Set.of(
                ToolFaceRegistry.ACTION_READ,
                ToolFaceRegistry.ACTION_WRITE,
                ToolFaceRegistry.ACTION_DELETE,
                ToolFaceRegistry.ACTION_NETWORK,
                ToolFaceRegistry.ACTION_PLUGIN_INVOKE,
                ToolFaceRegistry.ACTION_TEAM_TASK_MANAGE,
                ToolFaceRegistry.ACTION_DECISION_PROPOSE,
                ToolFaceRegistry.ACTION_CALENDAR_WRITE,
                ToolFaceRegistry.ACTION_SPAWN_AGENT,
                ToolFaceRegistry.ACTION_AUTOMATION_SELF_MANAGE,
                ToolFaceRegistry.ACTION_SCRATCHPAD_SELF_MANAGE,
                ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH,
                ToolFaceRegistry.ACTION_HARNESS_HISTORY_READ));
        table.put(SystemGrantPresetCatalog.WS_EDITOR, Set.of(
                ToolFaceRegistry.ACTION_READ,
                ToolFaceRegistry.ACTION_WRITE,
                ToolFaceRegistry.ACTION_DELETE,
                ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS,
                ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME,
                ToolFaceRegistry.ACTION_PLUGIN_INVOKE,
                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY,
                ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT,
                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MCP,
                ToolFaceRegistry.ACTION_TEAM_TASK_MANAGE,
                ToolFaceRegistry.ACTION_SESSION_PERMISSION_CONFIGURE,
                ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH,
                ToolFaceRegistry.ACTION_WORKSPACE_TASK_MANAGE,
                ToolFaceRegistry.ACTION_DECISION_PROPOSE,
                ToolFaceRegistry.ACTION_CALENDAR_WRITE,
                ToolFaceRegistry.ACTION_MANAGE_SESSION_CONFIG));
        table.put(SystemGrantPresetCatalog.AGENT_READER, Set.of(
                ToolFaceRegistry.ACTION_READ,
                ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME));
        table.put(SystemGrantPresetCatalog.AGENT_WORKER, Set.of(
                ToolFaceRegistry.ACTION_READ,
                ToolFaceRegistry.ACTION_WRITE,
                ToolFaceRegistry.ACTION_DELETE));
        table.put(SystemGrantPresetCatalog.WS_RUNNER, Set.of(
                ToolFaceRegistry.ACTION_EXEC,
                ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME));
        table.replaceAll((role, atoms) -> atoms.stream()
                .map(com.cc01cc.p.xihe.cp.policy.AtomNames::action)
                .collect(java.util.stream.Collectors.toUnmodifiableSet()));
        return table;
    }
    private static final Set<String> REVIEWED_EXEC_CARRIERS = Set.of(
            SystemGrantPresetCatalog.SUPER_ADMIN,
            SystemGrantPresetCatalog.ADMIN,
            SystemGrantPresetCatalog.USER,
            SystemGrantPresetCatalog.WS_OWNER,
            SystemGrantPresetCatalog.WS_RUNNER);
    @Test
    void agentDefaultsCannotExecute() {
        Set<String> instanceDefault = codeAtomsOf(SystemGrantPresetCatalog.AGENT_USER);
        Set<String> workspaceDefault = codeAtomsOf(SystemGrantPresetCatalog.WS_EDITOR);
        assertFalse(instanceDefault.contains(com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                        ToolFaceRegistry.ACTION_EXEC)),
                "DSD-1500 R2: the agent default INSTANCE role (AGENT_USER) must not carry exec — "
                        + "exec there means default-stack host command execution (job_host_adapter.rs "
                        + "documents no sandbox/policy)");
        assertFalse(workspaceDefault.contains(com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                        ToolFaceRegistry.ACTION_EXEC)),
                "DSD-1500 R2: the agent default WORKSPACE role (WS_EDITOR) must not carry exec — "
                        + "GrantIntersectionEvaluator.allows intersects every level, so one level "
                        + "holding exec is enough to keep the default stack executable");
        Set<String> union = new LinkedHashSet<>(instanceDefault);
        union.addAll(workspaceDefault);
        assertFalse(union.contains(com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                        ToolFaceRegistry.ACTION_EXEC)),
                "the default agent path (AGENT_USER ∪ WS_EDITOR, the task-116 invariant) must not "
                        + "contain exec; adding exec back to either role makes this test fail: " + union);
    }
    @Test
    void humansKeepTheirExecBecauseTheAgentSetIsASeparateList() {
        for (String humanRole : List.of(SystemGrantPresetCatalog.USER,
                SystemGrantPresetCatalog.ADMIN,
                SystemGrantPresetCatalog.SUPER_ADMIN)) {
        assertTrue(codeAtomsOf(humanRole).contains(com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                        ToolFaceRegistry.ACTION_EXEC)),
                    "R2 removes exec from the AGENT default only — the human role must keep it: "
                            + humanRole);
        }
    }
    @Test
    void onlyTheReviewedPresetsCarryExec() {
        Set<String> actual = new LinkedHashSet<>();
        for (SystemGrantPresetCatalog.PresetSeed seed : SystemGrantPresetCatalog.presetSeeds()) {
            for (SystemGrantPresetCatalog.AtomRef atom : seed.atoms()) {
            if (com.cc01cc.p.xihe.cp.policy.AtomNames.action(ToolFaceRegistry.ACTION_EXEC)
                    .equals(atom.actionClass())) {
                    actual.add(seed.name());
                }
            }
        }
        assertEquals(REVIEWED_EXEC_CARRIERS, actual,
                "exec carriers must be exactly the reviewed set — a new role that carries exec, or a "
                        + "preset that silently gained it, fails here");
    }
    @Test
    void terminalFacesConsumeTheExistingExecAtom() {
        ToolFaceRegistry registry = new ToolFaceRegistry();
        for (String tool : List.of(
                "terminal_start",
                "terminal_write",
                "terminal_read",
                "terminal_resize",
                "terminal_close",
                "terminal_wait")) {
            assertTrue(registry.known(tool), tool + " must be a registered tool face");
            assertEquals(
                    List.of(AtomNames.action(ToolFaceRegistry.ACTION_EXEC)),
                    registry.actionClassesOf(tool).stream().map(AtomNames::action).toList(),
                    tool + " must consume exactly the exec atom");
        }
        assertFalse(
                registry.known("terminal_exec"),
                "the terminal face must not be folded into a one-shot execute_command alias");
    }
    @Test
    void thePresetAtomsAreExactlyTheReviewedOnes() {
        for (Map.Entry<String, Set<String>> role : EXPECTED.entrySet()) {
            assertEquals(role.getValue(), codeAtomsOf(role.getKey()),
                    "preset atom set drifted from the reviewed contract: " + role.getKey());
            assertTrue(PermissionAtomCatalog.canBindToAgentPrincipal(List.of(role.getValue()
                            .toArray(String[]::new))),
                    "a preset an agent cannot be bound to is not a preset: " + role.getKey());
        }
    }
    @Test
    void thePresetsHaveTheirOwnFixedIdsInTheV87Space() {
        assertEquals(UUID.fromString("00000000-0000-4000-8000-000000000009"),
                SystemGrantPresetCatalog.AGENT_READER_ID);
        assertEquals(UUID.fromString("00000000-0000-4000-8000-000000000010"),
                SystemGrantPresetCatalog.AGENT_WORKER_ID);
        assertEquals(UUID.fromString("00000000-0000-4000-8000-000000000011"),
                SystemGrantPresetCatalog.WS_RUNNER_ID);
        Set<UUID> ids = new LinkedHashSet<>();
        SystemGrantPresetCatalog.presetSeeds().forEach(seed -> ids.add(seed.id()));
        assertEquals(SystemGrantPresetCatalog.presetSeeds().size(), ids.size(),
                "role ids stay unique — V179 inserts by id, a duplicate would collide on (id)");
    }
    private static Set<String> codeAtomsOf(String roleName) {
        Set<String> atoms = new LinkedHashSet<>();
        SystemGrantPresetCatalog.presetSeeds().stream()
                .filter(seed -> seed.name().equals(roleName))
                .findFirst()
                .orElseThrow(() -> new AssertionError("role seed missing: " + roleName))
                .atoms()
                .forEach(ref -> atoms.add(ref.actionClass()));
        return atoms;
    }
}
