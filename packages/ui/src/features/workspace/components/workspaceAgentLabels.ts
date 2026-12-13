import { useRuntimeT, useT } from "@/i18n/useT";
import { bareAtom } from "../../../stores/auth";

/**
 * canonical 原子名只用于 API 与审计，**界面上屏必须是可读词**。
 * 映射是**穷举 + fail-safe**：认识给本地化名；不认识一律收敛成「其他权限」，绝不回落裸名。
 */
const ATOM_LABEL_KEYS: Record<string, string> = {
    read: "agentActionRead",
    write: "agentActionWrite",
    delete: "agentActionDelete",
    exec: "agentActionExec",
    network: "agentActionNetwork",
    credential: "agentActionCredential",
    credential_use: "agentActionCredentialUse",
    credential_reveal: "agentActionCredentialReveal",
    credential_manage: "agentActionCredentialManage",
    clone: "agentActionClone",
    approve: "agentActionApprove",
    CREATE_ACCOUNT: "agentAtomCreateAccount",
    CREATE_TEMPLATE: "agentAtomCreateTemplate",
    MANAGE_WORKSPACE_AGENTS: "agentAtomManageWorkspaceAgents",
    SPAWN_AGENT: "agentAtomSpawnAgent",
    CREATE_SCHEDULED_TASK: "agentAtomCreateScheduledTask",
    MANAGE_SCHEDULED_TASK: "agentAtomManageScheduledTask",
    MANAGE_ROLES: "agentAtomManageRoles",
    GRANT_ANY_ATOM: "agentAtomGrantAnyAtom",
    CREATE_OWN_AGENT: "agentAtomCreateOwnAgent",
    MEMORY_WRITE: "agentAtomMemoryWrite",
    MEMORY_WRITE_SELF: "agentAtomMemoryWriteSelf",
    MANAGE_AGENT_PRINCIPALS: "agentAtomManageAgentPrincipals",
    MANAGE_WORKSPACE_MEMBERS: "agentAtomManageWorkspaceMembers",
    READ_INSTANCE_CONTENT: "agentAtomReadInstanceContent",
    VIEW_SECRET_CONTENT: "agentAtomViewSecretContent",
    MANAGE_SKILL_LIBRARY: "agentAtomManageSkillLibrary",
    MANAGE_PERSONAL_SKILLS: "agentAtomManagePersonalSkills",
    MANAGE_PROVIDER_CONNECTIONS: "agentAtomManageProviderConnections",
    USE_WORKSPACE_RUNTIME: "agentAtomUseWorkspaceRuntime",
    MANAGE_WORKSPACE_RUNTIME: "agentAtomManageWorkspaceRuntime",
    MANAGE_WORKSPACE_POLICY: "agentAtomManageWorkspacePolicy",
    TEAM_TASK_MANAGE: "agentAtomTeamTaskManage",
    "session:permission:configure": "agentAtomSessionPermissionConfigure",
    MANAGE_WORKSPACE_DEFAULT_CONFIG: "agentAtomManageWorkspaceDefaultConfig",
    WRITE_WORKSPACE_CONTENT: "agentAtomWriteWorkspaceContent",
    MANAGE_WORKSPACE_MCP: "agentAtomManageWorkspaceMcp",
    PLUGIN_MANAGE: "agentAtomPluginManage",
    PLUGIN_BIND: "agentAtomPluginBind",
    PLUGIN_INVOKE: "agentAtomPluginInvoke",
    PLUGIN_DATA: "agentAtomPluginData",
    MANAGE_ORG_UNITS: "agentAtomManageOrgUnits",
    MANAGE_ORG_UNIT_MEMBERS: "agentAtomManageOrgUnitMembers",
    READ_ORG_UNIT_MEMBERS: "agentAtomReadOrgUnitMembers",
};

/** `cap:` 角色/超管原子（不是动作，不能落进动作标签族）。 */
const CAP_LABEL_KEYS: Record<string, string> = {
    "cap:instance:super": "agentAtomCapInstanceSuper",
    "cap:instance:admin": "agentAtomCapInstanceAdmin",
    "cap:workspace:admin": "agentAtomCapWorkspaceAdmin",
};

export function useWorkspaceAgentLabels(extraLabels: Record<string, string> = {}) {
    const t = useT();
    const runtimeT = useRuntimeT();
    const atomLabels = { ...ATOM_LABEL_KEYS, ...extraLabels };

    function localizedLabel(key: string, fallbackKey: string): string {
        const full = `workspace.${key}`;
        const label = runtimeT(full);
        return label === full ? runtimeT(fallbackKey) : label;
    }

    function atomDisplayLabel(actionClass: string): string {
        const raw = actionClass.trim();
        if (raw === "") return t("workspace.agentAtomOther");
        // 工作区 MCP 资源（`mcp:<serverId>`）不是权限原子：给「工具名」而不是 canonical 拼写。
        if (raw.startsWith("mcp:")) {
            const server = raw.slice("mcp:".length).trim();
            return server === ""
                ? t("workspace.agentAtomOther")
                : t("workspace.agentAtomWorkspaceMcp", { server });
        }
        const capKey = CAP_LABEL_KEYS[raw];
        if (capKey) return localizedLabel(capKey, "workspace.agentAtomOther");
        const bare = bareAtom(raw);
        if (bare === null) return t("workspace.agentAtomOther");
        const key = atomLabels[bare];
        return key
            ? localizedLabel(key, "workspace.agentAtomOther")
            : t("workspace.agentAtomOther");
    }

    /**
     * hook 订阅的 `on` 是**开放的动作类**，不等同于权限原子：认识的走本地化；
     * `approval.ask` 这类小写工具类名保持原样。
     */
    function hookActionLabel(actionClass: string): string {
        const bare = bareAtom(actionClass) ?? actionClass;
        const known = atomLabels[bare];
        if (known) return localizedLabel(known, "workspace.agentAtomOther");
        return /^[a-z][a-z0-9_.]*$/.test(bare) ? bare : t("workspace.agentAtomOther");
    }

    return { atomDisplayLabel, hookActionLabel };
}
