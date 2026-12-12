package com.cc01cc.p.xihe.cp.policy;

import org.junit.jupiter.api.Test;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DefaultSetAtomMatrixTest {
    private static final List<String> PLAN_ATOMS = List.of(
            ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS,
            ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT,
            ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT,
            ToolFaceRegistry.ACTION_VIEW_SECRET_CONTENT,
            ToolFaceRegistry.ACTION_MANAGE_SKILL_LIBRARY,
            ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS,
            ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_RUNTIME,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS).stream()
            .map(com.cc01cc.p.xihe.cp.policy.AtomNames::action)
            .toList();
    private static final Map<String, Set<String>> EXPECTED = expected();
    private static Map<String, Set<String>> expected() {
        Map<String, Set<String>> table = new LinkedHashMap<>();
        table.put(SystemGrantPresetCatalog.SUPER_ADMIN, Set.copyOf(PLAN_ATOMS));
        table.put(SystemGrantPresetCatalog.ADMIN, Set.copyOf(PLAN_ATOMS));
        table.put(SystemGrantPresetCatalog.USER, Set.of());
        table.put(SystemGrantPresetCatalog.WS_OWNER, Set.of(
                ToolFaceRegistry.ACTION_MANAGE_SKILL_LIBRARY,
                ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS,
                ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME,
                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_RUNTIME,
                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY));
        table.put(SystemGrantPresetCatalog.WS_EDITOR, Set.of(
                ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS,
                ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME,
                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY));
        table.put(SystemGrantPresetCatalog.WS_VIEWER, Set.of(
                ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME));
        table.put(SystemGrantPresetCatalog.AGENT_DELEGATOR, Set.of());
        table.put(SystemGrantPresetCatalog.AGENT_USER, Set.of());
        table.put(SystemGrantPresetCatalog.AGENT_READER, Set.of(
                ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME));
        table.put(SystemGrantPresetCatalog.AGENT_WORKER, Set.of());
        table.put(SystemGrantPresetCatalog.WS_RUNNER, Set.of(
                ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME));
        table.put(SystemGrantPresetCatalog.ORG_LEADER, Set.of());
        table.replaceAll((role, atoms) -> atoms.stream()
                .map(com.cc01cc.p.xihe.cp.policy.AtomNames::action)
                .collect(java.util.stream.Collectors.toUnmodifiableSet()));
        return table;
    }
    private static Set<String> catalogRoleNames() {
        Set<String> names = new LinkedHashSet<>();
        SystemGrantPresetCatalog.presetSeeds().forEach(seed -> names.add(seed.name()));
        return names;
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
    @Test
    void everyCellOfTheGovernedAtomMatrixMatchesTheContract() {
        assertEquals(catalogRoleNames(), EXPECTED.keySet(),
                "the matrix must cover exactly the built-in roles — review a new role into EXPECTED "
                        + "instead of raising a count (V127 added AGENT_USER this way)");
        assertEquals(10, PLAN_ATOMS.size(), "N1–N10 must all be in the matrix");
        int checked = 0;
        for (Map.Entry<String, Set<String>> role : EXPECTED.entrySet()) {
            Set<String> held = codeAtomsOf(role.getKey());
            for (String atom : PLAN_ATOMS) {
                boolean expected = role.getValue().contains(atom);
                String cell = "atom=" + atom + " role=" + role.getKey();
                if (expected) {
                    assertTrue(held.contains(atom), "cell must hold but does not: " + cell);
                } else {
                    assertFalse(held.contains(atom), "cell must not hold but does: " + cell);
                }
                checked++;
            }
        }
        assertEquals(PLAN_ATOMS.size() * EXPECTED.size(), checked,
                "every atom × role cell must be visited; a shrunken table proves less");
    }
    @Test
    void nobodyGrantsTheMemberAtomToAWorkspaceRole() {
        assertFalse(codeAtomsOf(SystemGrantPresetCatalog.WS_OWNER)
                        .contains(com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS)),
                "WS_OWNER must not gain MANAGE_WORKSPACE_MEMBERS by default (D51-26)");
        assertFalse(codeAtomsOf(SystemGrantPresetCatalog.WS_EDITOR)
                .contains(com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                        ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS)));
        assertFalse(codeAtomsOf(SystemGrantPresetCatalog.WS_VIEWER)
                .contains(com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                        ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS)));
    }
    @Test
    void cloneIsAgentOnlyByDefault() {
        String clone = com.cc01cc.p.xihe.cp.policy.AtomNames.action(ToolFaceRegistry.ACTION_CLONE);
        assertTrue(codeAtomsOf(SystemGrantPresetCatalog.AGENT_DELEGATOR).contains(clone),
                "AGENT_DELEGATOR (Lead) keeps clone by default");
        for (String agentRole : List.of(SystemGrantPresetCatalog.AGENT_USER,
                SystemGrantPresetCatalog.AGENT_READER,
                SystemGrantPresetCatalog.AGENT_WORKER)) {
            assertFalse(codeAtomsOf(agentRole).contains(clone),
                    "ordinary agent preset must not carry clone by default: " + agentRole);
        }
        for (String humanRole : List.of(SystemGrantPresetCatalog.USER,
                SystemGrantPresetCatalog.ADMIN,
                SystemGrantPresetCatalog.WS_OWNER,
                SystemGrantPresetCatalog.WS_EDITOR,
                SystemGrantPresetCatalog.WS_VIEWER,
                SystemGrantPresetCatalog.WS_RUNNER,
                SystemGrantPresetCatalog.ORG_LEADER)) {
            assertFalse(codeAtomsOf(humanRole).contains(clone),
                    "human/workspace preset must not carry clone by default: " + humanRole);
        }
        assertTrue(codeAtomsOf(SystemGrantPresetCatalog.SUPER_ADMIN).contains(clone),
                "SUPER_ADMIN mirrors every action atom");
    }
    @Test
    void ordinaryAgentKeepsSpawnButNotClone() {
        String spawn = com.cc01cc.p.xihe.cp.policy.AtomNames.action(
                ToolFaceRegistry.ACTION_SPAWN_AGENT);
        String clone = com.cc01cc.p.xihe.cp.policy.AtomNames.action(ToolFaceRegistry.ACTION_CLONE);
        assertTrue(codeAtomsOf(SystemGrantPresetCatalog.AGENT_USER).contains(spawn),
                "AGENT_USER must keep SPAWN_AGENT so it can delegate to another agent");
        assertFalse(codeAtomsOf(SystemGrantPresetCatalog.AGENT_USER).contains(clone),
                "AGENT_USER must not derive a second instance of itself");
        assertTrue(codeAtomsOf(SystemGrantPresetCatalog.AGENT_DELEGATOR).containsAll(
                        Set.of(spawn, clone)),
                "AGENT_DELEGATOR remains the Lead-class self-derivation preset");
    }
    @Test
    void onlyTheInstanceAndManagementFacesAreForbiddenToAgentPrincipals() {
        Set<String> forbiddenByRuling = Set.of(
                ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT,
                ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT,
                ToolFaceRegistry.ACTION_VIEW_SECRET_CONTENT,
                ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS,
                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS,
                ToolFaceRegistry.ACTION_MEMORY_WRITE_SELF,
                ToolFaceRegistry.ACTION_CREATE_OWN_AGENT,
                ToolFaceRegistry.ACTION_PLUGIN_MANAGE,
                ToolFaceRegistry.ACTION_PLUGIN_BIND,
                ToolFaceRegistry.ACTION_PLUGIN_DATA,
                ToolFaceRegistry.ACTION_DECISION_EFFECTIVE,
                ToolFaceRegistry.ACTION_AUTOMATION_MANAGE);
        Set<String> bindableByRuling = Set.of(
                ToolFaceRegistry.ACTION_MANAGE_SKILL_LIBRARY,
                ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS,
                ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME,
                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_RUNTIME,
                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY,
                ToolFaceRegistry.ACTION_PLUGIN_INVOKE,
                ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH,
                ToolFaceRegistry.ACTION_DECISION_PROPOSE,
                ToolFaceRegistry.ACTION_WORKSPACE_TASK_MANAGE,
                ToolFaceRegistry.ACTION_CALENDAR_WRITE,
                ToolFaceRegistry.ACTION_AUTOMATION_SELF_MANAGE);
        for (String atom : forbiddenByRuling) {
            assertFalse(PermissionAtomCatalog.canBindToAgentPrincipal(List.of(atom)),
                    "must be forbidden to agent principals: " + atom);
        }
        for (String atom : bindableByRuling) {
            assertTrue(PermissionAtomCatalog.canBindToAgentPrincipal(List.of(atom)),
                    "must be grantable to agent principals (workspace capability): " + atom);
        }
        Set<String> forbidden = PermissionAtomCatalog.agentPrincipalForbiddenAtoms();
        for (String instanceOnly : PermissionCatalogData.INSTANCE_ONLY_ATOMS) {
            String canonical = PermissionAtomCatalog.atom(instanceOnly).name();
            if (ToolFaceRegistry.ACTION_CREDENTIAL_USE.equals(instanceOnly)) {
                assertFalse(forbidden.contains(canonical),
                        "task-1659 keeps credential_use agent-bindable (exact resource only)");
            } else {
                assertTrue(forbidden.contains(canonical),
                        "instance-only atom must be forbidden to agent principals: " + instanceOnly);
            }
        }
        assertTrue(PermissionAtomCatalog.canBindToAgentPrincipal(
                        List.of(ToolFaceRegistry.ACTION_CREDENTIAL_USE)),
                "task-1659: credential_use is agent-bindable; the cap keeps it exact-only");
    }
}
