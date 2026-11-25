<script setup lang="ts">
import { computed, reactive } from "vue";
import { useI18n } from "vue-i18n";
import { withErrorCode } from "../../../lib/errorMessages";
import AgentPrincipalDetailDrawer from "../../../components/settings/AgentPrincipalDetailDrawer.vue";
import { useWorkspaceAgentsPanel } from "../composables/useWorkspaceAgentsPanel";
import AgentCardHeader from "./agents/AgentCardHeader.vue";
import AgentCapSnapshotSection from "./agents/AgentCapSnapshotSection.vue";
import AgentCapEditorSection from "./agents/AgentCapEditorSection.vue";
import AgentMemorySection from "./agents/AgentMemorySection.vue";
import AgentRolesSection from "./agents/AgentRolesSection.vue";
import AgentSkillsSection from "./agents/AgentSkillsSection.vue";
import AgentDelegatedSection from "./agents/AgentDelegatedSection.vue";

/**
 * PLAN-0626 M3 (D26-05): the workspace Agent management surface — the same body the old
 * dialog rendered, but without a modal of its own. 两个宿主互斥，testid 只存在一次。
 * task-1098 tranche2：逻辑拆到 `../composables/useWorkspaceAgentsPanel`，章节拆到 `./agents/*`。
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
const panel = reactive(ctx);
const {
    agents,
    bindCandidate,
    canManageWorkspaceAgents,
    candidates,
    candidatesErrorCode,
    candidatesState,
    defaultAgentError,
    defaultAgentId,
    editingPrincipalId,
    error,
    loading,
    onPrincipalDetailChanged,
    principalDetail,
    principalDetailOpen,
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
        class="min-h-0 flex-1 space-y-5 overflow-y-auto px-4 py-3"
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
                    to="/settings/instance/agent-principals"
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

        <section class="space-y-3" aria-labelledby="workspace-agent-list-title">
            <div class="flex items-center justify-between">
                <h3 id="workspace-agent-list-title" class="text-sm font-semibold">
                    {{ t("workspace.boundAgents") }}
                </h3>
                <button
                    type="button"
                    data-testid="workspace-agent-refresh"
                    class="text-xs text-muted-foreground underline"
                    :disabled="loading"
                    @click="refreshAgentsAndCandidates"
                >
                    {{ t("workspace.refreshAgents") }}
                </button>
            </div>
            <!-- task-417 P1-6（408 盘点）：下面每行的能力徽标是 **CP 记录的冻结上限快照**，不是当前生效权限。
     列表读面给 permissionsSnapshot + capSource（WorkspaceAgentController:294-297）。
     **task-469 更新**：原注释「真源 resolveCapFor 没有公开读面」**已过期** —— cp-2 task-448
     落了 `GET /workspaces/{ws}/agents/{pid}/effective-cap`（WorkspaceAgentController:84，
     契约 EffectiveCapView / openapi:6994）。现在**详情/编辑区打开时读一次 live** 并单独标注
     （见下方 workspace-agent-effective-cap）；**列表仍用快照**（避免每行一次请求），
     两者并存不互相覆盖。UI 仍不得拿快照声称「这就是它现在的权限」。 -->
            <p
                class="text-xs text-muted-foreground"
                data-testid="workspace-agent-cap-snapshot-hint"
            >
                {{ t("workspace.agentCapSnapshotHint") }}
            </p>
            <!-- task-116：工作区还没有默认值时明说会发生什么（新建会话会先问），别让用户以为坏了。 -->
            <p
                v-if="!loading && !defaultAgentId"
                class="text-xs text-muted-foreground"
                data-testid="workspace-agent-default-hint"
            >
                {{ t("workspaceAgents.noDefaultHint") }}
            </p>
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
            >
                {{ t("workspace.noBoundAgent") }}
            </p>
            <article
                v-for="agent in agents"
                :key="agent.principalId"
                class="space-y-3 rounded-lg border p-3"
                :data-testid="`workspace-agent-${agent.principalId}`"
            >
                <AgentCardHeader :panel="panel" :agent="agent" :workspace-id="workspaceId" />
                <AgentCapSnapshotSection
                    v-if="editingPrincipalId !== agent.principalId"
                    :panel="panel"
                    :agent="agent"
                    :workspace-id="workspaceId"
                />
                <AgentCapEditorSection v-else :panel="panel" :agent="agent" />
                <AgentMemorySection :panel="panel" :agent="agent" />
                <AgentRolesSection :panel="panel" :agent="agent" />
                <AgentSkillsSection :panel="panel" :agent="agent" />
                <AgentDelegatedSection :panel="panel" :agent="agent" />
            </article>
        </section>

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

    <AgentPrincipalDetailDrawer
        v-model:open="principalDetailOpen"
        :principal="principalDetail"
        :workspace-id="workspaceId"
        :editable-sections="['hooks']"
        :unknown-sections="['model', 'delegation']"
        @changed="onPrincipalDetailChanged"
    />
</template>
