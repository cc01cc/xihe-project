import { computed, type Ref } from "vue";
import { useRuntimeT, useT, widenTranslate } from "@/i18n/useT";
import { bareAtom } from "../../../stores/auth";
import { logger } from "../../../lib/logger";
import {
    ApiError,
    api,
    request,
    type SelfPermissionsView,
    type WorkspaceAgentBinding,
} from "../../../composables/api";
import { causeErrorToastText, presentCauseError, withErrorCode } from "../../../lib/errorMessages";
import type { AgentsPanelState, WorkspaceAgentBindableCandidate } from "./agentsPanelState";

/**
 * 智能体列表 / 候选 / 能力投影 / 默认主体 / 绑定解绑禁用。
 */
export function useAgentsPanelList(opts: {
    workspaceId: () => string;
    state: AgentsPanelState;
    canManageWorkspaceAgents: Ref<boolean | null>;
}) {
    const t = useT();
    const runtimeT = useRuntimeT();
    const {
        agents,
        loading,
        saving,
        error,
        status,
        defaultAgentBusy,
        defaultAgentError,
        candidates,
        candidatesState,
        candidatesErrorCode,
        capabilityState,
        instanceAtoms,
        workspaceAtoms,
        unbindConfirmationId,
        disableConfirmationId,
    } = opts.state;
    const canManageWorkspaceAgents = opts.canManageWorkspaceAgents;

    const defaultAgentId = computed<string>(
        () => agents.value.find((agent) => agent.isDefault === true)?.principalId ?? "",
    );

    function agentDefaultModel(agent: WorkspaceAgentBinding): string {
        const provider = agent.defaultModelProvider,
            model = agent.defaultModelName;
        if (!provider && !model) return "";
        return `${provider ?? "—"} / ${model ?? "—"}`;
    }

    /** 可操作性来自能力投影；CP 对每次写入作最终授权。 */
    function canDisable(): boolean {
        return canManageWorkspaceAgents.value === true;
    }

    /** 只读展示 hook 订阅：advisor kind 列表（kind 是开放串，UI 不解释 config）。 */
    function hookKinds(agent: WorkspaceAgentBinding): string[] {
        return (agent.hooks?.advisors ?? []).map((advisor) => advisor.kind);
    }

    /** 订阅的动作类并集（跨 advisor 去重保序）——wire 里在 `advisors[].on`，不在顶层。 */
    function hookActionClasses(agent: WorkspaceAgentBinding): string[] {
        const seen = new Set<string>();
        for (const advisor of agent.hooks?.advisors ?? []) {
            for (const actionClass of advisor.on) {
                if (actionClass !== "") seen.add(actionClass);
            }
        }
        return [...seen];
    }

    async function loadAgents() {
        loading.value = true;
        error.value = "";
        status.value = "";
        try {
            agents.value = await api.getWorkspaceAgents(opts.workspaceId());
        } catch (cause) {
            logger.warn("Load workspace agents failed", cause);
            error.value = causeErrorToastText(
                widenTranslate(t),
                cause,
                t("workspace.agentLoadFailed"),
            );
        } finally {
            loading.value = false;
        }
    }

    /**
     * 可绑定候选读面（与列表分开调用；带标志时缺原子是**整请求 403**）。
     * `forbidden` = 缺权限、`ready + 空数组` = 状态、`failed` = 读取失败，三者必须分开。
     */
    async function loadCandidates() {
        candidatesState.value = "loading";
        candidatesErrorCode.value = "";
        try {
            const raw = await request<{ bindableCandidates?: Array<Record<string, unknown>> }>(
                `/workspaces/${encodeURIComponent(opts.workspaceId())}/agents?includeBindable=true`,
            );
            const boundIds = new Set(
                agents.value
                    .filter((agent) => agent.bound === true)
                    .map((agent) => agent.principalId),
            );
            candidates.value = (raw.bindableCandidates ?? []).flatMap((row) => {
                const principalId = typeof row.principalId === "string" ? row.principalId : "";
                const origin =
                    row.origin === "USER" || row.origin === "SYSTEM_PRESET" ? row.origin : null;
                if (!principalId || origin === null || boundIds.has(principalId)) {
                    if (principalId && origin === null) {
                        logger.warn(
                            "[agents] bindable candidate origin missing or invalid; skipped",
                        );
                    }
                    return [];
                }
                return [
                    {
                        principalId,
                        name: typeof row.name === "string" && row.name ? row.name : principalId,
                        origin,
                        disabled: row.disabled === true,
                        isDefault: row.isDefault === true,
                        bindable: row.bindable === true,
                        unbindableReason:
                            typeof row.unbindableReason === "string" ? row.unbindableReason : null,
                    } satisfies WorkspaceAgentBindableCandidate,
                ];
            });
            candidatesState.value = "ready";
        } catch (cause) {
            const code = cause instanceof ApiError ? (cause.problem?.code ?? "") : "";
            if (cause instanceof ApiError && cause.problem?.status === 403) {
                candidates.value = [];
                candidatesState.value = "forbidden";
                candidatesErrorCode.value = code;
                return;
            }
            logger.warn("Load bindable agent candidates failed", cause);
            candidates.value = [];
            candidatesState.value = "failed";
            candidatesErrorCode.value = code;
        }
    }

    /** 列表与候选必须**先后**读：候选去重依赖已绑定集合。 */
    async function refreshAgentsAndCandidates() {
        await loadAgents();
        await loadCandidates();
    }

    async function loadCapabilityProjection() {
        capabilityState.value = "loading";
        try {
            const self: SelfPermissionsView = await api.getSelfPermissions();
            instanceAtoms.value = (self.instancePermissions ?? [])
                .map((atom) => bareAtom(atom.actionClass))
                .filter((value): value is string => value !== null);
            const workspace = (self.workspaces ?? []).find(
                (item) => item.workspaceId === opts.workspaceId(),
            );
            const scoped = (workspace?.permissions ?? [])
                    .map((atom) => bareAtom(atom.actionClass))
                    .filter((value): value is string => value !== null),
                hasWildcard = (self.instancePermissions ?? []).some(
                    (atom) => atom.resource === "*",
                );
            workspaceAtoms.value =
                scoped.length > 0 ? scoped : hasWildcard ? instanceAtoms.value : [];
            capabilityState.value = "ready";
        } catch (cause) {
            capabilityState.value = "failed";
            logger.warn("Load agent capability failed", cause);
            error.value = causeErrorToastText(
                widenTranslate(t),
                cause,
                t("workspace.agentLoadFailed"),
            );
        }
    }

    /**
     * 缺权限读成可操作提示；本地化文案 + 稳定码，detail 只进日志。
     */
    function agentErrorMessage(cause: unknown, forbiddenKey: string, fallbackKey: string): string {
        if (cause instanceof ApiError && cause.problem.code === "FORBIDDEN") {
            return withErrorCode(runtimeT(forbiddenKey), cause.problem.code);
        }
        logger.warn("Workspace agent action failed", cause);
        const code = cause instanceof ApiError ? cause.problem?.code : undefined;
        return withErrorCode(runtimeT(fallbackKey), code);
    }

    /** 默认智能体写入，不做乐观更新（成功后重读列表）。 */
    async function setDefaultAgent(agent: WorkspaceAgentBinding): Promise<void> {
        if (saving.value || canManageWorkspaceAgents.value !== true) return;
        defaultAgentError.value = "";
        defaultAgentBusy.value = agent.principalId;
        try {
            await api.setWorkspaceAgentDefault(opts.workspaceId(), agent.principalId);
            await loadAgents();
        } catch (cause) {
            logger.warn("Set default Workspace Agent failed", cause);
            defaultAgentError.value = presentCauseError(
                widenTranslate(t),
                cause,
                t("workspaceAgents.setDefaultFailed"),
            ).copy;
        } finally {
            defaultAgentBusy.value = null;
        }
    }

    async function clearDefaultAgent(agent: WorkspaceAgentBinding): Promise<void> {
        if (saving.value || canManageWorkspaceAgents.value !== true) return;
        defaultAgentError.value = "";
        defaultAgentBusy.value = agent.principalId;
        try {
            await api.clearWorkspaceAgentDefault(opts.workspaceId(), agent.principalId);
            await loadAgents();
        } catch (cause) {
            logger.warn("Clear default Workspace Agent failed", cause);
            defaultAgentError.value = presentCauseError(
                widenTranslate(t),
                cause,
                t("workspaceAgents.clearDefaultFailed"),
            ).copy;
        } finally {
            defaultAgentBusy.value = null;
        }
    }

    /** 禁用是两步确认（第一步只换文案），并要求调用方先看清后果。 */
    async function disableAgent(agent: WorkspaceAgentBinding) {
        if (!canDisable() || saving.value) return;
        if (disableConfirmationId.value !== agent.principalId) {
            disableConfirmationId.value = agent.principalId;
            unbindConfirmationId.value = null;
            return;
        }
        saving.value = true;
        error.value = "";
        try {
            await api.disableAgentPrincipal(agent.principalId);
            disableConfirmationId.value = null;
            await loadAgents();
            status.value = t("workspace.agentDisabledSuccess");
        } catch (cause) {
            error.value = agentErrorMessage(
                cause,
                "workspace.agentDisableForbidden",
                "workspace.agentDisableFailed",
            );
        } finally {
            saving.value = false;
        }
    }

    /**
     * 绑定一个主体到本工作区 —— **幂等** `setWorkspaceCap` 且**省略** `permissions`
     * （CP 记 `capSource=baseline`）。
     */
    async function bindPrincipal(principalId: string) {
        if (saving.value || canManageWorkspaceAgents.value !== true) return;
        saving.value = true;
        error.value = "";
        try {
            await api.updateWorkspaceAgentCap(opts.workspaceId(), principalId, undefined);
            await refreshAgentsAndCandidates();
            status.value = t("workspace.agentBound");
        } catch (cause) {
            error.value = agentErrorMessage(
                cause,
                "workspace.agentBindForbidden",
                "workspace.agentBindFailed",
            );
        } finally {
            saving.value = false;
        }
    }

    function bindExistingAgent(agent: WorkspaceAgentBinding) {
        return bindPrincipal(agent.principalId);
    }

    /** 候选行绑定。`bindable=false` 时**不可点**，原因直接显示在行上。 */
    function bindCandidate(candidate: WorkspaceAgentBindableCandidate) {
        if (!candidate.bindable) return;
        return bindPrincipal(candidate.principalId);
    }

    async function unbind(agent: WorkspaceAgentBinding) {
        if (unbindConfirmationId.value !== agent.principalId || saving.value) {
            unbindConfirmationId.value = agent.principalId;
            return;
        }
        saving.value = true;
        error.value = "";
        try {
            await api.deleteWorkspaceAgent(opts.workspaceId(), agent.principalId);
            unbindConfirmationId.value = null;
            await refreshAgentsAndCandidates();
            status.value = t("workspace.agentUnboundSuccess");
        } catch (cause) {
            logger.warn("Delete workspace agent failed", cause);
            error.value = causeErrorToastText(
                widenTranslate(t),
                cause,
                t("workspace.agentUnbindFailed"),
            );
        } finally {
            saving.value = false;
        }
    }

    return {
        defaultAgentId,
        agentDefaultModel,
        canDisable,
        hookKinds,
        hookActionClasses,
        agentErrorMessage,
        loadAgents,
        loadCandidates,
        refreshAgentsAndCandidates,
        loadCapabilityProjection,
        setDefaultAgent,
        clearDefaultAgent,
        disableAgent,
        bindPrincipal,
        bindExistingAgent,
        bindCandidate,
        unbind,
    };
}
