import { computed, watch } from "vue";
import { useI18n } from "vue-i18n";
import { bareAtom } from "../../../stores/auth";
import { logger } from "../../../lib/logger";
import { api, type ApiPreset, type WorkspaceAgentBinding } from "../../../composables/api";
import { grantSourceLabelKey } from "../../../i18n/grantSourceLabels";
import { presentCauseError } from "../../../lib/errorMessages";
import type { AgentsPanelState, McpServerOption } from "./agentsPanelState";

/**
 * 权限上限编辑 / live 生效权限 / 访问预设 / MCP 网关授权（task-1098 tranche2 外移）。
 */
export function useAgentsPanelCapability(opts: {
    workspaceId: () => string;
    state: AgentsPanelState;
    canManageWorkspaceAgents: () => boolean | null;
    loadAgents: () => Promise<void>;
    agentErrorMessage: (cause: unknown, forbiddenKey: string, fallbackKey: string) => string;
}) {
    const { t } = useI18n();
    const {
        permissions,
        editingPrincipalId,
        effectiveCap,
        effectiveCapLoading,
        effectiveCapError,
        capMode,
        selectedPresetId,
        presetImportMessage,
        roleCandidates,
        mcpServers,
        mcpState,
        mcpError,
        instanceAtoms,
        workspaceAtoms,
        saving,
        error,
        status,
    } = opts.state;
    let mcpGeneration = 0;

    const effectiveCapProvenanceChips = computed(() => {
        const cap = effectiveCap.value;
        if (!cap) return [];
        const ids = [
            ...new Set([...cap.provenance.principalGrantIds, ...cap.provenance.bindingGrantIds]),
        ];
        const unknown = t("workspace.agentEffectiveCapSource.unknown");
        return ids.map((grantId) => {
            const raw = cap.provenance.grantSources[grantId];
            if (raw === undefined) return { grantId, label: unknown, labelled: false };
            const key = grantSourceLabelKey(raw);
            return key
                ? { grantId, label: t(key), labelled: true }
                : { grantId, label: `${raw} · ${unknown}`, labelled: false };
        });
    });
    const effectiveCapProvenanceLabelled = computed(() => ({
        labelled: effectiveCapProvenanceChips.value.filter((chip) => chip.labelled).length,
        unknown: effectiveCapProvenanceChips.value.filter((chip) => !chip.labelled).length,
    }));

    /** task-928 / 卡面要求 2：显式勾选权限**提交前**本地预判（CP 仍是最终授权方）。 */
    const explicitCapExceedsActor = computed<string[]>(() => {
        if (capMode.value !== "explicit") return [];
        const held = new Set([...workspaceAtoms.value, ...instanceAtoms.value]);
        return permissions.value
            .map((permission) => bareAtom(permission.actionClass))
            .filter((atom): atom is string => atom !== null && !held.has(atom));
    });
    const capExceedsActorError = computed(() =>
        explicitCapExceedsActor.value.length > 0 ? t("workspace.agentCapExceedsActor") : "",
    );

    function gatewayActionsHeldByActor(): string[] {
        const held = new Set([...workspaceAtoms.value, ...instanceAtoms.value]);
        return ["read", "write", "delete", "exec", "network", "PLUGIN_INVOKE"].filter((action) =>
            held.has(action),
        );
    }

    function mcpResource(server: McpServerOption): string | null {
        return server.canonicalId ? `mcp:${server.canonicalId}` : null;
    }

    function isMcpServerSelectable(server: McpServerOption): boolean {
        return server.canonicalId !== null;
    }

    function hasMcpGrant(server: McpServerOption): boolean {
        const resource = mcpResource(server);
        return (
            resource !== null &&
            permissions.value.some((permission) => permission.resource === resource)
        );
    }

    /**
     * 「允许该主体经此 MCP server」= 给操作者自己持有的网关动作各补一条 `mcp:<serverId>` 通道授权。
     * 操作者没持有的动作不会替它授出去（D-1921 的 AND 门）。
     */
    function toggleMcpGrant(server: McpServerOption, checked: boolean): void {
        const resource = mcpResource(server);
        if (resource === null) return;
        const withoutServer = permissions.value.filter(
            (permission) => permission.resource !== resource,
        );
        if (!checked) {
            permissions.value = withoutServer;
            return;
        }
        const actions = gatewayActionsHeldByActor();
        permissions.value = [
            ...withoutServer,
            ...actions.map((actionClass) => ({ actionClass, resource })),
        ];
    }

    /** 预设原子 → 权限草稿行：只收可授予工作区、非 capability、非 `$request` 的动作原子。 */
    function presetDraftRows(preset: ApiPreset): Array<{ actionClass: string; resource: string }> {
        return preset.atoms.flatMap((atom) => {
            if (atom.capability || atom.agentPrincipalForbidden || atom.scopeClass === "instance") {
                return [];
            }
            if (atom.resource === "$request") return [];
            const actionClass = bareAtom(atom.name);
            return actionClass === null ? [] : [{ actionClass, resource: atom.resource }];
        });
    }

    /**
     * 导入预设 = 把模板**当时的原子**展开成具体授权行，写进可继续编辑的草稿。
     * 用户裁定（R39）：「预设只是一个模板，它并没有任何的约束力」。
     */
    function importPresetAtoms(): void {
        const preset = roleCandidates.value.find(
            (candidate) => candidate.id === selectedPresetId.value,
        );
        presetImportMessage.value = "";
        if (!preset) return;
        const keyOf = (permission: { actionClass: string; resource?: string }) =>
            `${bareAtom(permission.actionClass) ?? permission.actionClass}|${permission.resource ?? "*"}`;
        const seen = new Set(permissions.value.map(keyOf));
        const added = presetDraftRows(preset).filter((row) => {
            const key = keyOf(row);
            if (seen.has(key)) return false;
            seen.add(key);
            return true;
        });
        permissions.value = [...permissions.value, ...added];
        capMode.value = "explicit";
        presetImportMessage.value = t("workspace.agentPresetImportDone", { count: added.length });
    }

    async function loadMcpServers() {
        const generation = ++mcpGeneration;
        mcpState.value = "loading";
        mcpError.value = "";
        try {
            const doc = await api.getMcpConfig(opts.workspaceId());
            if (generation !== mcpGeneration) return;
            let servers = doc.mcpServers;
            if (typeof servers === "string") {
                const parsed: unknown = servers.trim() === "" ? {} : JSON.parse(servers);
                servers = isPlainObject(parsed) ? (parsed as Record<string, unknown>) : {};
            }
            const canonicalIds = isPlainObject(doc.canonicalIds) ? doc.canonicalIds : {};
            mcpServers.value =
                servers && typeof servers === "object" && !Array.isArray(servers)
                    ? Object.keys(servers)
                          .filter((name) => name.trim() !== "")
                          .map((name) => {
                              const canonical = canonicalIds[name];
                              return {
                                  name,
                                  canonicalId:
                                      typeof canonical === "string" && canonical.trim() !== ""
                                          ? canonical
                                          : null,
                              };
                          })
                    : [];
            mcpState.value = "ready";
        } catch (cause) {
            if (generation !== mcpGeneration) return;
            mcpState.value = "failed";
            mcpError.value = presentCauseError(t, cause, t("workspace.agentMcpFailed")).copy;
        }
    }

    function isPlainObject(value: unknown): value is Record<string, unknown> {
        return typeof value === "object" && value !== null && !Array.isArray(value);
    }

    function hasPermission(actionClass: string): boolean {
        return permissions.value.some((permission) => permission.actionClass === actionClass);
    }

    function permissionResource(actionClass: string): string {
        return (
            permissions.value.find((permission) => permission.actionClass === actionClass)
                ?.resource ?? "*"
        );
    }

    function togglePermission(actionClass: string, checked: boolean) {
        if (!checked) {
            permissions.value = permissions.value.filter(
                (permission) => permission.actionClass !== actionClass,
            );
            return;
        }
        if (!hasPermission(actionClass)) {
            permissions.value = [...permissions.value, { actionClass, resource: "*" }];
        }
    }

    function setPermissionResource(actionClass: string, resource: string) {
        const index = permissions.value.findIndex(
            (permission) => permission.actionClass === actionClass,
        );
        const next = resource.trim() || "*";
        if (index >= 0) {
            permissions.value[index] = { ...permissions.value[index]!, resource: next };
            return;
        }
        permissions.value = [...permissions.value, { actionClass, resource: next }];
    }

    function startEditing(agent: WorkspaceAgentBinding) {
        if (opts.canManageWorkspaceAgents() !== true) return;
        editingPrincipalId.value = agent.principalId;
        // task-904: CP stores/returns canonical `action:` names; the editor compares bare names.
        permissions.value = agent.permissionsSnapshot.flatMap((permission) => {
            const actionClass = bareAtom(permission.actionClass);
            return actionClass === null ? [] : [{ ...permission, actionClass }];
        });
        // 47A：回显以 CP 记的 `capSource` 为准（`baseline` ⇒ 继承态）。
        capMode.value = agent.capSource === "baseline" ? "inherit" : "explicit";
        error.value = "";
        selectedPresetId.value = "";
        presetImportMessage.value = "";
        // task-469：打开编辑区时读**一次** live 生效权限（不是每行一次请求）。
        void loadEffectiveCap(agent.principalId);
        // task-959：访问预设候选按需补齐（与 RBAC 区共用 `/presets` 读面）。
        void loadPresetCandidates();
    }

    async function loadPresetCandidates(): Promise<void> {
        if (roleCandidates.value.length > 0) return;
        try {
            const presets = await api.listPresets(opts.workspaceId());
            // 与 RBAC 区同一过滤口径：agent 主体不可授予的原子整行剔除。
            roleCandidates.value = presets.filter(
                (preset) => !preset.atoms.some((atom) => atom.agentPrincipalForbidden),
            );
        } catch (cause) {
            logger.warn("Load workspace presets for agent config failed", cause);
        }
    }

    /**
     * task-469：**当前生效权限（LIVE）**，与列表的冻结上限快照**并存且各自标注**。
     * 失败显式呈现，不静默回落到快照。
     */
    async function loadEffectiveCap(principalId: string) {
        effectiveCapLoading.value = true;
        effectiveCapError.value = "";
        effectiveCap.value = null;
        try {
            const view = await api.getWorkspaceAgentEffectiveCap(opts.workspaceId(), principalId);
            if (editingPrincipalId.value !== principalId) return;
            effectiveCap.value = view;
        } catch (cause) {
            if (editingPrincipalId.value !== principalId) return;
            effectiveCapError.value = opts.agentErrorMessage(
                cause,
                "workspace.agentEffectiveCapForbidden",
                "workspace.agentEffectiveCapError",
            );
        } finally {
            if (editingPrincipalId.value === principalId) effectiveCapLoading.value = false;
        }
    }

    // 关闭编辑区时清掉 live 面，避免下次打开先闪上一次的主体权限。
    watch(editingPrincipalId, (id) => {
        if (id !== null) return;
        effectiveCap.value = null;
        effectiveCapError.value = "";
        effectiveCapLoading.value = false;
    });

    async function saveCap(agent: WorkspaceAgentBinding) {
        if (saving.value || opts.canManageWorkspaceAgents() !== true) return;
        saving.value = true;
        error.value = "";
        try {
            // 47A：三态 → 三种请求体。继承 = **不传**该字段；显式（含 `[]`）= 传数组。
            await api.updateWorkspaceAgentCap(
                opts.workspaceId(),
                agent.principalId,
                capMode.value === "inherit" ? undefined : permissions.value,
            );
            editingPrincipalId.value = null;
            await opts.loadAgents();
            status.value = t("workspace.agentCapSaved");
        } catch (cause) {
            error.value = opts.agentErrorMessage(
                cause,
                "workspace.agentBindForbidden",
                "workspace.agentSaveFailed",
            );
        } finally {
            saving.value = false;
        }
    }

    return {
        effectiveCapProvenanceChips,
        effectiveCapProvenanceLabelled,
        explicitCapExceedsActor,
        capExceedsActorError,
        gatewayActionsHeldByActor,
        mcpResource,
        isMcpServerSelectable,
        hasMcpGrant,
        toggleMcpGrant,
        presetDraftRows,
        importPresetAtoms,
        loadMcpServers,
        isPlainObject,
        hasPermission,
        permissionResource,
        togglePermission,
        setPermissionResource,
        startEditing,
        loadPresetCandidates,
        loadEffectiveCap,
        saveCap,
    };
}
