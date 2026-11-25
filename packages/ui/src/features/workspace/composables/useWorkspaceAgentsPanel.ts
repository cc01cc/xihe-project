import { computed, nextTick, onMounted, watch, type Ref, type UnwrapNestedRefs } from "vue";
import { createAgentsPanelState, type AgentsPanelState } from "./agentsPanelState";
import { useAgentsPanelList } from "./useAgentsPanelList";
import { useAgentsPanelCapability } from "./useAgentsPanelCapability";
import { useAgentsPanelMemory } from "./useAgentsPanelMemory";
import { useAgentsPanelRbac } from "./useAgentsPanelRbac";
import { useAgentsPanelSpawn } from "./useAgentsPanelSpawn";
import { useAgentsPanelDetail } from "./useAgentsPanelDetail";
import { useWorkspaceAgentLabels } from "../components/workspaceAgentLabels";

/**
 * WorkspaceAgentsPanel 组合根（task-1098 tranche2）。
 *
 * <p>状态在 `agentsPanelState`（ref 身份稳定），动作按域拆分；本函数只做接线、
 * 首次加载与深链展开（task-44 / D-1440）。</p>
 */
export function useWorkspaceAgentsPanel(
    props: {
        workspaceId: string;
        expandPrincipalId?: string | null;
    },
    options: {
        canManageWorkspaceAgents?: (state: AgentsPanelState) => Ref<boolean | null>;
        canWriteMemories?: (state: AgentsPanelState) => Ref<boolean | null>;
        extraAtomLabels?: Record<string, string>;
    } = {},
) {
    const state = createAgentsPanelState();
    const canManageWorkspaceAgents =
        options.canManageWorkspaceAgents?.(state) ??
        computed<boolean | null>(() => {
            if (state.capabilityState.value !== "ready") return null;
            return state.workspaceAtoms.value.includes("MANAGE_WORKSPACE_AGENTS");
        });
    const canWriteMemories =
        options.canWriteMemories?.(state) ??
        computed<boolean | null>(() => {
            if (state.capabilityState.value !== "ready") return null;
            return state.workspaceAtoms.value.includes("MEMORY_WRITE");
        });
    const list = useAgentsPanelList({
        workspaceId: () => props.workspaceId,
        state,
        canManageWorkspaceAgents,
    });
    const capability = useAgentsPanelCapability({
        workspaceId: () => props.workspaceId,
        state,
        canManageWorkspaceAgents: () => canManageWorkspaceAgents.value,
        loadAgents: list.loadAgents,
        agentErrorMessage: list.agentErrorMessage,
    });
    const memory = useAgentsPanelMemory({
        workspaceId: () => props.workspaceId,
        state,
    });
    const rbac = useAgentsPanelRbac({
        workspaceId: () => props.workspaceId,
        state,
        canManageWorkspaceAgents: () => canManageWorkspaceAgents.value,
    });
    const spawn = useAgentsPanelSpawn({ workspaceId: () => props.workspaceId, state });
    const detail = useAgentsPanelDetail({ state });
    const labels = useWorkspaceAgentLabels(options.extraAtomLabels);

    onMounted(() => {
        // Every open is a fresh mount (dock activation or mobile modal).
        memory.resetMemoryPanel();
        void list.refreshAgentsAndCandidates();
        void list.loadCapabilityProjection();
        // task-959：MCP 可见集是工作区级读面，与 agent 列表并行加载。
        void capability.loadMcpServers();
    });

    /**
     * task-44（D-1440 / A 方案）：把「深链带进来的主体」展开成用户点一下会得到的样子。
     * ① 只展开一次；② 列表还没到 / 主体不在本工作区 ⇒ 什么都不做；③ 展开后滚到该行。
     */
    async function applyExpandRequest() {
        const target = props.expandPrincipalId ?? null;
        if (target === null) return;
        const agent = state.agents.value.find((entry) => entry.principalId === target);
        if (!agent) return;
        if (state.appliedExpandId.value !== target) {
            state.appliedExpandId.value = target;
            if (state.memoryPrincipalId.value !== target) {
                memory.resetMemoryPanel();
                state.memoryPrincipalId.value = target;
                void memory.loadMemories(target);
            }
            if (state.rbacPrincipalId.value !== target) {
                state.rbacPrincipalId.value = target;
                void rbac.loadRbac(target);
            }
            await nextTick();
            const row = document.querySelector(`[data-testid="workspace-agent-${target}"]`);
            // jsdom 没有 scrollIntoView：判据是真实浏览器里滚到位，不是单测里调到了。
            row?.scrollIntoView?.({ block: "center" });
        }
        // 深链**不得**绕过写面门禁：只有真持 MANAGE_WORKSPACE_AGENTS 才展开权限编辑区。
        if (
            canManageWorkspaceAgents.value === true &&
            state.appliedCapExpandId.value !== target &&
            state.editingPrincipalId.value !== target
        ) {
            state.appliedCapExpandId.value = target;
            capability.startEditing(agent);
        }
    }

    watch(
        [() => props.expandPrincipalId, state.agents, canManageWorkspaceAgents],
        () => void applyExpandRequest(),
        { flush: "post", immediate: true },
    );

    return {
        ...state,
        canManageWorkspaceAgents,
        canWriteMemories,
        ...list,
        ...capability,
        ...memory,
        ...rbac,
        ...spawn,
        ...detail,
        ...labels,
    };
}

export type WorkspaceAgentsPanelContext = ReturnType<typeof useWorkspaceAgentsPanel>;
/** `reactive(ctx)` 之后传给子组件的形状（嵌套 ref 在属性访问时自动解包）。 */
export type WorkspaceAgentsPanelReactive = UnwrapNestedRefs<WorkspaceAgentsPanelContext>;
