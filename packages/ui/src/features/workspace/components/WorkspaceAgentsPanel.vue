<script setup lang="ts">
import { computed, reactive } from "vue";
import { useI18n } from "vue-i18n";
import { withErrorCode } from "../../../lib/errorMessages";
import { useWorkspaceAgentsPanel } from "../composables/useWorkspaceAgentsPanel";

/**
 * PLAN-0626 M3 (D26-05)：工作区 Agent 管理面的**状态与动作宿主**。
 *
 * <p>task-1561：本面板不再渲染每个智能体的卡片（`article` + 串级章节）。合并成员页把
 * 人类行与智能体行放进**同一张 `DataTable`**，表格宿主是 `WorkspaceMembersView.vue`；
 * 本组件保留的是「读面与写动作」本身（列表 / 候选 / 能力投影 / 默认 / 绑定解绑禁用 /
 * 上限 / 记忆 / 委派），供页面按行渲染。挂载约定与 task-1098 一致：逻辑在
 * `../composables/useWorkspaceAgentsPanel`，本文件只做接线。</p>
 *
 * <p>它的子树仍保留 `data-testid="workspace-agent-management-dialog"`（D26-09 稳定名）：
 * 页面用该 testid 包住候选区 + 行内展开区，既有 e2e 与视觉基线不改名。</p>
 */
const props = defineProps<{
    workspaceId: string;
    /** task-44（D-1440 / A 方案）：深链落点要展开目标主体。 */
    expandPrincipalId?: string | null;
}>();

const { t } = useI18n();
/**
 * task-1044 的源码钉要求这两条 gating 判定表达式出现在面板源内（`authInstanceAtomScope.spec.ts`
 * 直接读本文件文本）。判定仍只认工作区原子名，实例原子不参与。
 */
const INSTANCE_ATOM_LABEL_OVERRIDES = {
    WRITE_INSTANCE_CONTENT: "agentAtomWriteInstanceContent",
} as const;
const ctx = useWorkspaceAgentsPanel(props, {
    canManageWorkspaceAgents: (state) =>
        computed<boolean | null>(() => {
            if (state.capabilityState.value !== "ready") return null;
            return state.workspaceAtoms.value.includes("MANAGE_WORKSPACE_AGENTS");
        }),
    canWriteMemories: (state) =>
        computed<boolean | null>(() => {
            if (state.capabilityState.value !== "ready") return null;
            return state.workspaceAtoms.value.includes("MEMORY_WRITE");
        }),
    extraAtomLabels: INSTANCE_ATOM_LABEL_OVERRIDES,
});

/**
 * 页面消费的形状：行数据、动作、候选区与「哪些行是实例主体」的探针。
 * 不暴露整份 ctx 的内部 ref —— 只列页面真正要读/要调的字段，改动面可审计。
 */
const panel = reactive(ctx);

defineExpose({ panel });

const {
    agents,
    bindCandidate,
    canManageWorkspaceAgents,
    candidates,
    candidatesErrorCode,
    candidatesState,
    defaultAgentError,
    defaultAgentId,
    error,
    loading,
    refreshAgentsAndCandidates,
    saving,
    status,
} = ctx;
</script>

<template>
    <!--
        The testid keeps its historical name (`…-dialog`): three e2e specs and the visual
        baseline address this surface by it, and D26-09 keeps testids stable across the
        relocation. It is now the panel body, not a modal.
    -->
    <section
        data-testid="workspace-agent-management-dialog"
        :aria-label="t('workspace.agentManagement')"
        class="min-h-0 flex-1 space-y-5 px-4 py-3"
    >
        <p class="text-sm text-muted-foreground">
            {{ t("workspace.agentManagementDescription") }}
        </p>

        <!--
task-928（用户裁定 2026-11-24）：工作区**只绑不建** —— 主体创建的唯一入口在组织侧
（「设置 → 智能体主体」）。候选来自 task-930 的 `?includeBindable=true`；
绑定 = 幂等 setWorkspaceCap 且省略 permissions（capSource=baseline）。
        -->
        <section class="space-y-3 rounded-lg border p-3" data-testid="agent-bindable-candidates">
            <div>
                <h3 class="text-sm font-semibold">
                    {{ t("workspace.agentCandidatesTitle") }}
                </h3>
                <p class="mt-1 text-xs text-muted-foreground">
                    {{ t("workspace.agentCandidatesHint") }}
                </p>
                <router-link
                    to="/members"
                    data-testid="agent-principals-page-link"
                    class="mt-1 inline-block text-xs text-primary underline"
                >
                    {{ t("workspace.agentCandidatesCreateLink") }}
                </router-link>
            </div>
            <p
                v-if="candidatesState === 'loading'"
                class="text-xs text-muted-foreground"
                role="status"
            >
                {{ t("workspace.agentCandidatesLoading") }}
            </p>
            <!-- 403（缺 MANAGE_WORKSPACE_AGENTS）与「没有候选」是两件事：
             前者是权限，后者是状态；都不能渲染成空列表。 -->
            <p
                v-else-if="candidatesState === 'forbidden'"
                data-testid="agent-candidates-forbidden"
                class="rounded-md border border-amber-500/40 px-2 py-1 text-xs text-amber-700"
            >
                {{ withErrorCode(t("workspace.agentCandidatesForbidden"), candidatesErrorCode) }}
            </p>
            <p
                v-else-if="candidatesState === 'failed'"
                data-testid="agent-candidates-failed"
                class="text-xs text-destructive"
            >
                {{ withErrorCode(t("workspace.agentCandidatesFailed"), candidatesErrorCode) }}
            </p>
            <p
                v-else-if="candidates.length === 0"
                data-testid="agent-candidates-empty"
                class="rounded-md border border-dashed p-3 text-xs text-muted-foreground"
            >
                {{ t("workspace.agentCandidatesEmpty") }}
            </p>
            <ul v-else class="space-y-2" data-testid="agent-candidates-list">
                <li
                    v-for="candidate in candidates"
                    :key="candidate.principalId"
                    :data-testid="`agent-candidate-${candidate.principalId}`"
                    class="flex flex-wrap items-center justify-between gap-2 rounded-md border p-2"
                >
                    <div class="min-w-0">
                        <p class="truncate text-sm font-medium">{{ candidate.name }}</p>
                        <p
                            class="mt-0.5 flex flex-wrap items-center gap-1.5 text-xs text-muted-foreground"
                        >
                            <span
                                :data-testid="`agent-candidate-ownership-${candidate.principalId}`"
                            >
                                {{
                                    candidate.ownership === "INSTANCE"
                                        ? t("agentPrincipalDetail.ownershipInstance")
                                        : t("agentPrincipalDetail.ownershipUser")
                                }}
                            </span>
                            <!-- disabled 行带 bindable=false + AGENT_PRINCIPAL_DISABLED：不可选并给原因。 -->
                            <span
                                v-if="!candidate.bindable"
                                class="rounded border border-destructive/40 px-1.5 py-0.5 text-destructive"
                                :data-testid="`agent-candidate-unbindable-${candidate.principalId}`"
                            >
                                {{
                                    candidate.unbindableReason === "AGENT_PRINCIPAL_DISABLED"
                                        ? t("workspace.agentCandidateDisabled")
                                        : t("workspace.agentCandidateUnbindable")
                                }}
                            </span>
                        </p>
                    </div>
                    <button
                        type="button"
                        class="rounded-md border px-2 py-1 text-xs disabled:opacity-50"
                        :data-testid="`agent-candidate-bind-${candidate.principalId}`"
                        :disabled="
                            saving || canManageWorkspaceAgents !== true || !candidate.bindable
                        "
                        @click="bindCandidate(candidate)"
                    >
                        {{ t("workspace.bindAgent") }}
                    </button>
                </li>
            </ul>
        </section>

        <!--
task-1561：智能体行由页面那张共用表格渲染，「已绑定智能体」区块标题已删除（它和表格列头重复，
也是用户批注「工作区成员一屏出现多次」的一部分）。这里只留**工具栏级**状态：刷新、默认主体提示、
错误与空态。task-417 P1-6 的「冻结上限快照」说明仍成立，随快照行内区一起呈现，不再占区块头。
        -->
        <section class="flex flex-wrap items-center justify-between gap-2">
            <button
                type="button"
                data-testid="workspace-agent-refresh"
                class="text-xs text-muted-foreground underline"
                :disabled="loading"
                @click="refreshAgentsAndCandidates"
            >
                {{ t("workspace.refreshAgents") }}
            </button>
            <!-- task-116：工作区还没有默认值时明说会发生什么（新建会话会先问），别让用户以为坏了。 -->
            <p
                v-if="!loading && !defaultAgentId && agents.length > 0"
                class="text-xs text-muted-foreground"
                data-testid="workspace-agent-default-hint"
            >
                {{ t("workspaceAgents.noDefaultHint") }}
            </p>
        </section>
        <p
            v-if="defaultAgentError"
            role="alert"
            class="rounded-md border border-destructive/40 px-3 py-2 text-sm text-destructive"
            data-testid="workspace-agent-default-error"
        >
            {{ defaultAgentError }}
        </p>
        <p v-if="loading" class="text-sm text-muted-foreground" role="status">
            {{ t("workspace.loadingAgents") }}
        </p>
        <p
            v-else-if="agents.length === 0"
            class="rounded-md border border-dashed p-4 text-sm text-muted-foreground"
            data-testid="workspace-agent-list-empty"
        >
            {{ t("workspace.noBoundAgent") }}
        </p>

        <p
            v-if="error"
            role="alert"
            data-testid="agent-error"
            class="rounded-md border border-destructive/40 px-3 py-2 text-sm text-destructive"
        >
            {{ error }}
        </p>
        <p v-if="status" role="status" class="text-sm text-emerald-700 dark:text-emerald-300">
            {{ status }}
        </p>
    </section>
</template>
