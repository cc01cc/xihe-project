package com.cc01cc.p.xihe.cp.policy;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Immutable vocabulary and preset declarations shared by the policy catalogs.
 *
 * <p>The ordering of every list is part of the persisted catalog contract. Preset construction is
 * nested behind a lazy holder so vocabularies can be read while {@link PermissionAtomCatalog} is
 * still initializing without creating a static-initialization cycle.</p>
 */
final class PermissionCatalogData {

    /**
     * The single "agent principal may never hold this atom" set: instance administration,
     * credential reveal/manage, account/template/role/principal management, capabilities and
     * workspace management. Workspace-domain atoms such as runtime use and policy management stay
     * outside it.
     *
     * <p>{@code credential_use} is deliberately absent: task-1659 allows an agent principal to
     * hold it, but only as an exact {@code credential:<uuid>} atom. The exact-resource rule is
     * enforced where the cap is consumed ({@link CredentialUseCap}) and where the binding is
     * written ({@link CredentialBindingService#normalizeResources}); a wildcard grant remains a
     * human ceiling and never authorizes an agent use.</p>
     */
    static final Set<String> AGENT_FORBIDDEN_ATOMS = Set.of(
            ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT,
            ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT,
            ToolFaceRegistry.ACTION_VIEW_SECRET_CONTENT,
            ToolFaceRegistry.ACTION_CREDENTIAL_REVEAL,
            ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE,
            ToolFaceRegistry.ACTION_CREATE_ACCOUNT,
            ToolFaceRegistry.ACTION_CREATE_TEMPLATE,
            ToolFaceRegistry.ACTION_MANAGE_ROLES,
            ToolFaceRegistry.ACTION_GRANT_ANY_ATOM,
            ToolFaceRegistry.ACTION_MEMORY_WRITE_SELF,
            ToolFaceRegistry.ACTION_CREATE_OWN_AGENT,
            ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS,
            ToolFaceRegistry.ACTION_AGENT_OWNER_READ,
            ToolFaceRegistry.ACTION_AGENT_GOVERNANCE_READ,
            ToolFaceRegistry.ACTION_AGENT_OWNER_CONFIGURE,
            ToolFaceRegistry.ACTION_AGENT_CONFIGURE,
            ToolFaceRegistry.ACTION_AGENT_OWNER_STOP,
            ToolFaceRegistry.ACTION_AGENT_LIFECYCLE_MANAGE,
            ToolFaceRegistry.ACTION_AGENT_OWNER_TRANSFER,
            ToolFaceRegistry.ACTION_AGENT_OWNER_BREAK_GLASS,
            PermissionAtomCatalog.CAP_INSTANCE_SUPER,
            PermissionAtomCatalog.CAP_INSTANCE_ADMIN,
            PermissionAtomCatalog.CAP_WORKSPACE_ADMIN,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS,
            ToolFaceRegistry.ACTION_PLUGIN_MANAGE,
            ToolFaceRegistry.ACTION_PLUGIN_BIND,
            ToolFaceRegistry.ACTION_PLUGIN_DATA,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG,
            ToolFaceRegistry.ACTION_MANAGE_PERSONAL_SKILLS,
            ToolFaceRegistry.ACTION_DECISION_EFFECTIVE,
            ToolFaceRegistry.ACTION_AUTOMATION_MANAGE,
            ToolFaceRegistry.ACTION_SCRATCHPAD_ADMIN_READ,
            ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS,
            ToolFaceRegistry.ACTION_MANAGE_ORG_UNIT_MEMBERS,
            ToolFaceRegistry.ACTION_READ_ORG_UNIT_MEMBERS);

    /** Persisted vocabulary order; append new atoms instead of reordering existing entries. */
    static final List<String> ACTION_ATOM_NAMES = List.of(
            ToolFaceRegistry.ACTION_READ,
            ToolFaceRegistry.ACTION_WRITE,
            ToolFaceRegistry.ACTION_DELETE,
            ToolFaceRegistry.ACTION_EXEC,
            ToolFaceRegistry.ACTION_NETWORK,
            ToolFaceRegistry.ACTION_CREDENTIAL_USE,
            ToolFaceRegistry.ACTION_CREDENTIAL_REVEAL,
            ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE,
            ToolFaceRegistry.ACTION_CREATE_ACCOUNT,
            ToolFaceRegistry.ACTION_CREATE_TEMPLATE,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
            ToolFaceRegistry.ACTION_SPAWN_AGENT,
            ToolFaceRegistry.ACTION_CREATE_SCHEDULED_TASK,
            ToolFaceRegistry.ACTION_MANAGE_SCHEDULED_TASK,
            ToolFaceRegistry.ACTION_MANAGE_ROLES,
            ToolFaceRegistry.ACTION_CREATE_OWN_AGENT,
            ToolFaceRegistry.ACTION_MEMORY_WRITE,
            ToolFaceRegistry.ACTION_MEMORY_WRITE_SELF,
            ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS,
            ToolFaceRegistry.ACTION_AGENT_OWNER_READ,
            ToolFaceRegistry.ACTION_AGENT_GOVERNANCE_READ,
            ToolFaceRegistry.ACTION_AGENT_OWNER_CONFIGURE,
            ToolFaceRegistry.ACTION_AGENT_CONFIGURE,
            ToolFaceRegistry.ACTION_AGENT_OWNER_STOP,
            ToolFaceRegistry.ACTION_AGENT_LIFECYCLE_MANAGE,
            ToolFaceRegistry.ACTION_AGENT_OWNER_TRANSFER,
            ToolFaceRegistry.ACTION_AGENT_OWNER_BREAK_GLASS,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS,
            ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT,
            ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT,
            ToolFaceRegistry.ACTION_VIEW_SECRET_CONTENT,
            ToolFaceRegistry.ACTION_MANAGE_SKILL_LIBRARY,
            ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS,
            ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_RUNTIME,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY,
            ToolFaceRegistry.ACTION_GRANT_ANY_ATOM,
            ToolFaceRegistry.ACTION_PLUGIN_MANAGE,
            ToolFaceRegistry.ACTION_PLUGIN_BIND,
            ToolFaceRegistry.ACTION_PLUGIN_INVOKE,
            ToolFaceRegistry.ACTION_PLUGIN_DATA,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG,
            ToolFaceRegistry.ACTION_MANAGE_PERSONAL_SKILLS,
            ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MCP,
            ToolFaceRegistry.ACTION_MANAGE_ORG_UNITS,
            ToolFaceRegistry.ACTION_MANAGE_ORG_UNIT_MEMBERS,
            ToolFaceRegistry.ACTION_READ_ORG_UNIT_MEMBERS,
            ToolFaceRegistry.ACTION_TEAM_TASK_MANAGE,
            ToolFaceRegistry.ACTION_SESSION_PERMISSION_CONFIGURE,
            ToolFaceRegistry.ACTION_APPROVE,
            ToolFaceRegistry.ACTION_CLONE,
            ToolFaceRegistry.ACTION_MANAGE_SESSION_CONFIG,
            ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH,
            ToolFaceRegistry.ACTION_DECISION_PROPOSE,
            ToolFaceRegistry.ACTION_DECISION_EFFECTIVE,
            ToolFaceRegistry.ACTION_WORKSPACE_TASK_MANAGE,
            ToolFaceRegistry.ACTION_CALENDAR_WRITE,
            ToolFaceRegistry.ACTION_AUTOMATION_SELF_MANAGE,
            ToolFaceRegistry.ACTION_AUTOMATION_MANAGE,
            ToolFaceRegistry.ACTION_SCRATCHPAD_SELF_MANAGE,
            ToolFaceRegistry.ACTION_SCRATCHPAD_ADMIN_READ,
            ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH,
            ToolFaceRegistry.ACTION_HARNESS_HISTORY_READ);

    static final List<String> CAPABILITY_ATOM_NAMES = List.of(
            PermissionAtomCatalog.CAP_INSTANCE_SUPER,
            PermissionAtomCatalog.CAP_INSTANCE_ADMIN,
            PermissionAtomCatalog.CAP_WORKSPACE_ADMIN);

    /**
     * Decision #27 instance-only atoms. The org-unit governance atoms are intentionally absent until
     * M2-8c decides their scope; changing that by guessing would make them unbindable.
     */
    static final Set<String> INSTANCE_ONLY_ATOMS = Set.of(
            ToolFaceRegistry.ACTION_CREDENTIAL_USE,
            ToolFaceRegistry.ACTION_CREDENTIAL_REVEAL,
            ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE,
            ToolFaceRegistry.ACTION_CREATE_ACCOUNT,
            ToolFaceRegistry.ACTION_CREATE_TEMPLATE,
            ToolFaceRegistry.ACTION_MANAGE_ROLES,
            ToolFaceRegistry.ACTION_GRANT_ANY_ATOM,
            ToolFaceRegistry.ACTION_CREATE_OWN_AGENT,
            ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS,
            ToolFaceRegistry.ACTION_AGENT_OWNER_READ,
            ToolFaceRegistry.ACTION_AGENT_GOVERNANCE_READ,
            ToolFaceRegistry.ACTION_AGENT_OWNER_CONFIGURE,
            ToolFaceRegistry.ACTION_AGENT_CONFIGURE,
            ToolFaceRegistry.ACTION_AGENT_OWNER_STOP,
            ToolFaceRegistry.ACTION_AGENT_LIFECYCLE_MANAGE,
            ToolFaceRegistry.ACTION_AGENT_OWNER_TRANSFER,
            ToolFaceRegistry.ACTION_AGENT_OWNER_BREAK_GLASS,
            ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT,
            ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT,
            ToolFaceRegistry.ACTION_VIEW_SECRET_CONTENT,
            ToolFaceRegistry.ACTION_PLUGIN_MANAGE,
            ToolFaceRegistry.ACTION_PLUGIN_DATA,
            ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG,
            ToolFaceRegistry.ACTION_MANAGE_PERSONAL_SKILLS,
            ToolFaceRegistry.ACTION_SCRATCHPAD_ADMIN_READ,
            PermissionAtomCatalog.CAP_INSTANCE_SUPER,
            PermissionAtomCatalog.CAP_INSTANCE_ADMIN);

    private PermissionCatalogData() {
    }

    static List<SystemGrantPresetCatalog.PresetSeed> presetSeeds() {
        return Presets.SEEDS;
    }

    static List<SystemGrantPresetCatalog.AtomRef> mcpCeilingAtoms() {
        return Presets.MCP_CEILING_ATOMS;
    }

    /**
     * D-1935: the atoms an ordinary agent holds by baseline but a human preset never carries.
     * The owner-subset rule (D-160) must skip these, otherwise no human owner could ever raise
     * an inherited workspace cap for an agent.
     */
    static List<SystemGrantPresetCatalog.AtomRef> agentBaseAtoms() {
        return Presets.AGENT_BASE_ATOMS;
    }

    /** Preset construction is lazy; it may call back into the initialized runtime catalog. */
    private static final class Presets {

        /** Gateway calls need the action atom and the corresponding {@code mcp:*} ceiling row. */
        private static final List<String> MCP_GATEWAY_ACTIONS = List.of(
                ToolFaceRegistry.ACTION_READ,
                ToolFaceRegistry.ACTION_WRITE,
                ToolFaceRegistry.ACTION_DELETE,
                ToolFaceRegistry.ACTION_EXEC,
                ToolFaceRegistry.ACTION_NETWORK,
                ToolFaceRegistry.ACTION_PLUGIN_INVOKE);

        private static final List<SystemGrantPresetCatalog.AtomRef> MCP_CEILING_ATOMS =
                mcpCeiling(MCP_GATEWAY_ACTIONS);

        private static final List<SystemGrantPresetCatalog.AtomRef> WS_OWNER_MCP_CEILING =
                mcpCeiling(List.of(
                        ToolFaceRegistry.ACTION_READ,
                        ToolFaceRegistry.ACTION_WRITE,
                        ToolFaceRegistry.ACTION_DELETE,
                        ToolFaceRegistry.ACTION_EXEC,
                        ToolFaceRegistry.ACTION_PLUGIN_INVOKE));

        private static final List<SystemGrantPresetCatalog.AtomRef> CREDENTIAL_ATOMS = List.of(
                wildcard(ToolFaceRegistry.ACTION_CREDENTIAL_USE),
                wildcard(ToolFaceRegistry.ACTION_CREDENTIAL_REVEAL),
                wildcard(ToolFaceRegistry.ACTION_CREDENTIAL_MANAGE));

        /** Shared by ADMIN, WS_OWNER and WS_EDITOR; WS_VIEWER deliberately does not carry it. */
        private static final List<SystemGrantPresetCatalog.AtomRef> SESSION_WRITE_ATOMS = List.of(
                wildcard(ToolFaceRegistry.ACTION_SESSION_PERMISSION_CONFIGURE),
                wildcard(ToolFaceRegistry.ACTION_MANAGE_SESSION_CONFIG));

        /** Human registration base: builtin plugin invocation plus the collaboration faces. */
        private static final List<SystemGrantPresetCatalog.AtomRef> BASE_ATOMS = List.of(
                wildcard(ToolFaceRegistry.ACTION_READ),
                wildcard(ToolFaceRegistry.ACTION_WRITE),
                wildcard(ToolFaceRegistry.ACTION_DELETE),
                wildcard(ToolFaceRegistry.ACTION_EXEC),
                wildcard(ToolFaceRegistry.ACTION_NETWORK),
                wildcard(ToolFaceRegistry.ACTION_PLUGIN_INVOKE),
                wildcard(ToolFaceRegistry.ACTION_DECISION_PROPOSE),
                wildcard(ToolFaceRegistry.ACTION_CALENDAR_WRITE),
                wildcard(ToolFaceRegistry.ACTION_TEAM_TASK_MANAGE),
                wildcard(ToolFaceRegistry.ACTION_AUTOMATION_SELF_MANAGE),
                wildcard(ToolFaceRegistry.ACTION_SCRATCHPAD_SELF_MANAGE),
                // task-1840: browsing imported history is a workspace-filtered read face, so it
                // belongs to the ordinary account/agent default rather than a separate grant.
                wildcard(ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH),
                wildcard(ToolFaceRegistry.ACTION_HARNESS_HISTORY_READ));

        /** Agent default: the human base minus exec; execution is an explicit WS_RUNNER grant. */
        private static final List<SystemGrantPresetCatalog.AtomRef> AGENT_BASE_ATOMS = List.of(
                wildcard(ToolFaceRegistry.ACTION_READ),
                wildcard(ToolFaceRegistry.ACTION_WRITE),
                wildcard(ToolFaceRegistry.ACTION_DELETE),
                wildcard(ToolFaceRegistry.ACTION_NETWORK),
                // CLONE ruling: the ordinary agent may delegate to ANOTHER agent, but may not
                // derive a second instance of itself; that self-derivation atom stays on the
                // AGENT_DELEGATOR (Lead) preset only.
                wildcard(ToolFaceRegistry.ACTION_SPAWN_AGENT),
                wildcard(ToolFaceRegistry.ACTION_PLUGIN_INVOKE),
                wildcard(ToolFaceRegistry.ACTION_TEAM_TASK_MANAGE),
                wildcard(ToolFaceRegistry.ACTION_DECISION_PROPOSE),
                wildcard(ToolFaceRegistry.ACTION_CALENDAR_WRITE),
                wildcard(ToolFaceRegistry.ACTION_AUTOMATION_SELF_MANAGE),
                wildcard(ToolFaceRegistry.ACTION_SCRATCHPAD_SELF_MANAGE),
                // task-1840: search/read are split atoms, but both are ordinary agent read faces;
                // the CP catalog still applies workspace + owner visibility before returning rows.
                wildcard(ToolFaceRegistry.ACTION_HARNESS_HISTORY_SEARCH),
                wildcard(ToolFaceRegistry.ACTION_HARNESS_HISTORY_READ));

        /** Registration defaults; ADMIN and SUPER_ADMIN inherit these through their seed concat. */
        private static final List<SystemGrantPresetCatalog.AtomRef> USER_DEFAULT_ATOMS = concat(
                BASE_ATOMS,
                List.of(
                        wildcard(ToolFaceRegistry.ACTION_CREATE_OWN_AGENT),
                        wildcard(ToolFaceRegistry.ACTION_MEMORY_WRITE_SELF),
                        wildcard(ToolFaceRegistry.ACTION_MANAGE_PERSONAL_SKILLS)));

        private static final List<SystemGrantPresetCatalog.PresetSeed> SEEDS = List.of(
                new SystemGrantPresetCatalog.PresetSeed(
                        SystemGrantPresetCatalog.SUPER_ADMIN_ID,
                        SystemGrantPresetCatalog.SUPER_ADMIN,
                        "Super Administrator",
                        "Instance scope: every action atom plus every capability atom. Immutable.",
                        superAdminAtoms()),
                new SystemGrantPresetCatalog.PresetSeed(
                        SystemGrantPresetCatalog.ADMIN_ID,
                        SystemGrantPresetCatalog.ADMIN,
                        "Administrator",
                        "Instance scope: the user default set plus the three credential atoms, "
                                + "instance:admin, workspace:admin, the PLAN-0651 management "
                                + "atoms (agent principals, workspace members) and MANAGE_ROLES "
                                + "(PLAN-0673 D-168: ADMIN may delegate role management, bounded by "
                                + "the subset rule).",
                        concat(
                                USER_DEFAULT_ATOMS,
                                CREDENTIAL_ATOMS,
                                List.of(
                                        wildcard(PermissionAtomCatalog.CAP_INSTANCE_ADMIN),
                                        wildcard(PermissionAtomCatalog.CAP_WORKSPACE_ADMIN),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_ROLES),
                                        wildcard(ToolFaceRegistry.ACTION_PLUGIN_MANAGE),
                                        wildcard(ToolFaceRegistry.ACTION_PLUGIN_BIND),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_DEFAULT_CONFIG),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS),
                                        wildcard(ToolFaceRegistry.ACTION_AGENT_GOVERNANCE_READ),
                                        wildcard(ToolFaceRegistry.ACTION_AGENT_CONFIGURE),
                                        wildcard(ToolFaceRegistry.ACTION_AGENT_LIFECYCLE_MANAGE),
                                        wildcard(ToolFaceRegistry.ACTION_AGENT_OWNER_BREAK_GLASS),
                                        // transfer is SUPER_ADMIN-only; ADMIN never receives it.
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MEMBERS),
                                        wildcard(ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT),
                                        wildcard(ToolFaceRegistry.ACTION_WRITE_INSTANCE_CONTENT),
                                        wildcard(ToolFaceRegistry.ACTION_VIEW_SECRET_CONTENT),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_SKILL_LIBRARY),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS),
                                        wildcard(ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_RUNTIME),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY),
                                        wildcard(ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MCP),
                                        wildcard(ToolFaceRegistry.ACTION_APPROVE),
                                        wildcard(ToolFaceRegistry.ACTION_AUTOMATION_MANAGE)),
                                List.of(
                                        wildcard(ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH),
                                        wildcard(ToolFaceRegistry.ACTION_WORKSPACE_TASK_MANAGE),
                                        wildcard(ToolFaceRegistry.ACTION_DECISION_EFFECTIVE)),
                                SESSION_WRITE_ATOMS,
                                MCP_CEILING_ATOMS)),
                new SystemGrantPresetCatalog.PresetSeed(
                        SystemGrantPresetCatalog.USER_ID,
                        SystemGrantPresetCatalog.USER,
                        "User",
                        "Instance scope: the registration minimal set "
                                + "(read/write/delete/exec/network + PLUGIN_INVOKE) plus the "
                                + "own-agent create atom (PLAN-0750 M1) and the own-principal "
                                + "memory atom.",
                        USER_DEFAULT_ATOMS),
                new SystemGrantPresetCatalog.PresetSeed(
                        SystemGrantPresetCatalog.WS_OWNER_ID,
                        SystemGrantPresetCatalog.WS_OWNER,
                        "Workspace Owner",
                        "Workspace scope: editor actions plus workspace agent management "
                                + "and workspace:admin.",
                        concat(
                                List.of(
                                        wildcard(ToolFaceRegistry.ACTION_READ),
                                        wildcard(ToolFaceRegistry.ACTION_WRITE),
                                        wildcard(ToolFaceRegistry.ACTION_DELETE),
                                        wildcard(ToolFaceRegistry.ACTION_EXEC)),
                                List.of(
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS),
                                        wildcard(PermissionAtomCatalog.CAP_WORKSPACE_ADMIN),
                                        wildcard(ToolFaceRegistry.ACTION_MEMORY_WRITE),
                                        wildcard(ToolFaceRegistry.ACTION_PLUGIN_INVOKE),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_SKILL_LIBRARY),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS),
                                        wildcard(ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_RUNTIME),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY),
                                        wildcard(ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MCP),
                                        wildcard(ToolFaceRegistry.ACTION_TEAM_TASK_MANAGE),
                                        wildcard(ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH),
                                        wildcard(ToolFaceRegistry.ACTION_WORKSPACE_TASK_MANAGE),
                                        wildcard(ToolFaceRegistry.ACTION_DECISION_PROPOSE),
                                        wildcard(ToolFaceRegistry.ACTION_CALENDAR_WRITE),
                                        wildcard(ToolFaceRegistry.ACTION_DECISION_EFFECTIVE),
                                        wildcard(ToolFaceRegistry.ACTION_APPROVE),
                                        wildcard(ToolFaceRegistry.ACTION_AUTOMATION_MANAGE),
                                        wildcard(ToolFaceRegistry.ACTION_AUTOMATION_SELF_MANAGE)),
                                SESSION_WRITE_ATOMS,
                                WS_OWNER_MCP_CEILING)),
                new SystemGrantPresetCatalog.PresetSeed(
                        SystemGrantPresetCatalog.WS_EDITOR_ID,
                        SystemGrantPresetCatalog.WS_EDITOR,
                        "Workspace Editor",
                        "Workspace scope: read/write/delete.",
                        concat(
                                List.of(
                                        wildcard(ToolFaceRegistry.ACTION_READ),
                                        wildcard(ToolFaceRegistry.ACTION_WRITE),
                                        wildcard(ToolFaceRegistry.ACTION_DELETE),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS),
                                        wildcard(ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME),
                                        wildcard(ToolFaceRegistry.ACTION_PLUGIN_INVOKE),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_POLICY),
                                        wildcard(ToolFaceRegistry.ACTION_WRITE_WORKSPACE_CONTENT),
                                        wildcard(ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_MCP),
                                        wildcard(ToolFaceRegistry.ACTION_TEAM_TASK_MANAGE),
                                        wildcard(ToolFaceRegistry.ACTION_ANNOUNCEMENT_PUBLISH),
                                        wildcard(ToolFaceRegistry.ACTION_WORKSPACE_TASK_MANAGE),
                                        wildcard(ToolFaceRegistry.ACTION_DECISION_PROPOSE),
                                        wildcard(ToolFaceRegistry.ACTION_CALENDAR_WRITE)),
                                SESSION_WRITE_ATOMS)),
                new SystemGrantPresetCatalog.PresetSeed(
                        SystemGrantPresetCatalog.WS_VIEWER_ID,
                        SystemGrantPresetCatalog.WS_VIEWER,
                        "Workspace Viewer",
                        "Workspace scope: read only.",
                        List.of(
                                wildcard(ToolFaceRegistry.ACTION_READ),
                                wildcard(ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME))),
                new SystemGrantPresetCatalog.PresetSeed(
                        SystemGrantPresetCatalog.AGENT_DELEGATOR_ID,
                        SystemGrantPresetCatalog.AGENT_DELEGATOR,
                        "Agent Delegator",
                        "Workspace scope: delegate by creating child Sessions/Runs inside the same "
                                + "workspace. Intended for agent principals; bound explicitly.",
                        List.of(
                                wildcard(ToolFaceRegistry.ACTION_SPAWN_AGENT),
                                wildcard(ToolFaceRegistry.ACTION_CLONE))),
                new SystemGrantPresetCatalog.PresetSeed(
                        SystemGrantPresetCatalog.AGENT_USER_ID,
                        SystemGrantPresetCatalog.AGENT_USER,
                        "Agent User (default)",
                        "Instance scope: read/write/delete/network + PLUGIN_INVOKE — the agent "
                                + "default base set (BL-312 removed CREATE_OWN_AGENT; DSD-1500 removed "
                                + "exec).",
                        AGENT_BASE_ATOMS),
                new SystemGrantPresetCatalog.PresetSeed(
                        SystemGrantPresetCatalog.AGENT_READER_ID,
                        SystemGrantPresetCatalog.AGENT_READER,
                        "Agent Reader",
                        "Instance/workspace scope: read + workspace runtime — the read-only agent "
                                + "preset (WS_VIEWER's counterpart for agent principals).",
                        List.of(
                                wildcard(ToolFaceRegistry.ACTION_READ),
                                wildcard(ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME))),
                new SystemGrantPresetCatalog.PresetSeed(
                        SystemGrantPresetCatalog.AGENT_WORKER_ID,
                        SystemGrantPresetCatalog.AGENT_WORKER,
                        "Agent Worker",
                        "Instance/workspace scope: read/write/delete — the read+write agent preset "
                                + "with no exec (DSD-1500 R3).",
                        List.of(
                                wildcard(ToolFaceRegistry.ACTION_READ),
                                wildcard(ToolFaceRegistry.ACTION_WRITE),
                                wildcard(ToolFaceRegistry.ACTION_DELETE))),
                new SystemGrantPresetCatalog.PresetSeed(
                        SystemGrantPresetCatalog.WS_RUNNER_ID,
                        SystemGrantPresetCatalog.WS_RUNNER,
                        "Workspace Runner",
                        "Instance/workspace scope: exec + workspace runtime — the explicit execution "
                                + "preset (DSD-1500 R2/R3). Never granted by default.",
                        List.of(
                                wildcard(ToolFaceRegistry.ACTION_EXEC),
                                wildcard(ToolFaceRegistry.ACTION_USE_WORKSPACE_RUNTIME))),
                new SystemGrantPresetCatalog.PresetSeed(
                        SystemGrantPresetCatalog.ORG_LEADER_ID,
                        SystemGrantPresetCatalog.ORG_LEADER,
                        "Org Leader",
                        "Org-unit scope: manage units, their members and read member lists — the "
                                + "D-1118 governance whitelist. Bound explicitly inside one org unit.",
                        List.of(
                                wildcard(OrgUnitGovernancePolicy.ATOM_MANAGE_ORG_UNITS),
                                wildcard(OrgUnitGovernancePolicy.ATOM_MANAGE_ORG_UNIT_MEMBERS),
                                wildcard(OrgUnitGovernancePolicy.ATOM_READ_ORG_UNIT_MEMBERS))));

        private static List<SystemGrantPresetCatalog.AtomRef> superAdminAtoms() {
            List<SystemGrantPresetCatalog.AtomRef> atoms = new ArrayList<>();
            PermissionAtomCatalog.actionAtoms().forEach(name -> atoms.add(wildcard(name)));
            PermissionAtomCatalog.capabilityAtoms().forEach(name -> atoms.add(wildcard(name)));
            atoms.addAll(MCP_CEILING_ATOMS);
            return List.copyOf(atoms);
        }

        private static List<SystemGrantPresetCatalog.AtomRef> mcpCeiling(List<String> actions) {
            return actions.stream()
                    .map(action -> new SystemGrantPresetCatalog.AtomRef(
                            AtomNames.action(action), ResourceNamespaces.MCP_WILDCARD))
                    .toList();
        }

        private static SystemGrantPresetCatalog.AtomRef wildcard(String actionClass) {
            return SystemGrantPresetCatalog.AtomRef.wildcard(actionClass);
        }

        @SafeVarargs
        private static List<SystemGrantPresetCatalog.AtomRef> concat(
                List<SystemGrantPresetCatalog.AtomRef>... parts) {
            List<SystemGrantPresetCatalog.AtomRef> merged = new ArrayList<>();
            for (List<SystemGrantPresetCatalog.AtomRef> part : parts) {
                merged.addAll(part);
            }
            return List.copyOf(merged);
        }

        private Presets() {
        }
    }
}
