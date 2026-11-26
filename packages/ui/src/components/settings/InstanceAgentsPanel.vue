<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { RouterLink } from "vue-router";
import { Bot, Plus } from "@lucide/vue";

import { useAuthStore } from "../../stores/auth";
import { useInstanceWriteGate } from "../../composables/useInstanceWriteGate";
import { logger } from "../../lib/logger";
import {
    listInstanceAgents,
    normalizeModelWhitelist,
    type InstanceAgent,
} from "../../services/instanceResources";
import { Button } from "../ui/button";
import { Skeleton } from "../ui/skeleton";
import {
    Empty,
    EmptyContent,
    EmptyDescription,
    EmptyHeader,
    EmptyMedia,
    EmptyTitle,
} from "../ui/empty";
import SettingsErrorSurface from "./SettingsErrorSurface.vue";
import InstanceAgentSkillsDialog from "../resources/InstanceAgentSkillsDialog.vue";
import AgentPrincipalDetailDrawer, {
    type AgentPrincipalDetail,
} from "./AgentPrincipalDetailDrawer.vue";
import InstanceAgentsTable from "./instance-agents/InstanceAgentsTable.vue";
import InstanceAgentCreateDialog from "./instance-agents/InstanceAgentCreateDialog.vue";
import InstanceAgentEditDialog from "./instance-agents/InstanceAgentEditDialog.vue";
import InstanceAgentDeleteDialog from "./instance-agents/InstanceAgentDeleteDialog.vue";

/**
 * task-165 · 实例层「平台智能体」面板（`/settings/instance/agents`）。
 *
 * <p><b>目标语义（D-1006 B4，用户 2026-11-12 裁定，未被 supersede）</b>：平台智能体默认全局可见、
 * **无需逐工作区绑定**、仅 instance admin 可建；不做 fork、不收录 `workspace_agents`。</p>
 *
 * <p><b>今天的真相（task-437 / D-1268，真栈实测）</b>：B4 **CP 尚未实现** —— 平台预置那一段从未建，
 * `AgentPrincipalService` 的工作区可达并集只有 REACH-GATED 一段，实例主体无 owner ⇒ 三条都不命中，
 * 因此在任何工作区都不可用。**task-1018：文案改说现状 + 动作** —— 不写「尚未实现」（路线图不印给用户）；
 * **不得**恢复旧承诺，**不得**把 B4 改写成「本来就要逐个绑定」（D-1265 的错，D-1268 已更正）。
 * 缺口登记 **BL-628**（P0·cp）。</p>
 *
 * <p><b>「接入」的入口在工作区面板，不在这里（task-437 收口 / D-1278）</b>：
 * `WorkspaceAgentsPanel.vue` 的 `bindExistingAgent()` 对列表里**每一行**发
 * `updateWorkspaceAgentCap(ws, pid, undefined)`（省略 `permissions` ⇒ CP 记 `capSource=baseline`，
 * 47A / D-1109），按钮文案 = `workspace.bindAgent`「绑定到此工作区」，testid `agent-bind-row-<pid>`。
 * 所以本页的正确形态是**文案指向那个动作**，而不是再放一个同义按钮。限制：那个列表是 REACH-GATED
 * 三臂（B4 平台预置段未建，BL-628）⇒ 文案不得承诺「一定能在列表里看到它」。</p>
 *
 * <p><b>与用户层 `agent-principals` 的区别</b>：那一页是「我的主体身份」（`created_by=self`），
 * 这一页是**全平台可用**的平台智能体。两页文案不得都叫「智能体」而不加限定词——左栏 id 仍是
 * `agents`，但显示名带「平台」前缀。</p>
 */
const { t, locale } = useI18n();
const auth = useAuthStore();

/**
 * 写侧（task-69 行 2，PLAN-0767 T3/T4）：CP 写面是**双门** ——
 * `InstanceAgentPrincipalController.java:60-62` 的 `INSTANCE_PRINCIPAL_WRITE_GATE`
 * = `holdsCapabilityAtom('instance:admin')` **and** `holdsActionAtom('MANAGE_AGENT_PRINCIPALS')`。
 * 两半都要查，只查前半就是「有 cap 无 atom 的人能点、点下去 403」。
 *
 * <p><b>本注释是防删的</b>：`hasInstanceAdminCapability` 单看像 `AGENTS.md` 禁止的
 * `isInstanceAdmin` 角色特判，其实它是 CP 双门**前半段的忠实镜像**（`cap:instance:admin`），
 * 删掉它 = UI 比 CP 宽。</p>
 *
 * <p><b>读侧故意没有判据</b>：CP 读面是 `@PreAuthorize("isAuthenticated()")`（同文件 `:74-75`）
 * ⇒ 平台智能体列表对**任何登录用户**都可见。此前用能力位把整块面板挡在 403 卡后面，属
 * **UI 比 CP 严** —— 藏了用户本来能看的东西。</p>
 */
const writeAtom = "MANAGE_AGENT_PRINCIPALS";

/**
 * task-420（D-1254）：写门从二态改**三态**（判据在 `useInstanceWriteGate`，此处只消费）。
 * 只有 `denied`（已读到且确实缺）才点名原子，`loading` 说加载中、`error` 给重试出口。
 * `canWrite` 语义不变（= CP 双门都过）。
 */
const { canWrite, state: writeGateState, retry: retryWriteGate } = useInstanceWriteGate(writeAtom);

/** 禁用理由随状态走：加载中/读取失败不得冒充「缺原子」（表与创建按钮共用同一份）。 */
const writeGateTitle = computed(() => {
    if (writeGateState.value === "allowed") return undefined;
    if (writeGateState.value === "loading") return t("settings.instanceResources.writeGateLoading");
    if (writeGateState.value === "error") return t("settings.instanceResources.writeGateError");
    return t("settings.instanceResources.writeAtomMissing", { atom: writeAtom });
});

const agents = ref<InstanceAgent[]>([]);
const loading = ref(false);
const loadCause = ref<unknown>(null);

const createOpen = ref(false);
const editTarget = ref<InstanceAgent | null>(null);
const deleteTarget = ref<InstanceAgent | null>(null);
/** task-402：技能面目标（与编辑/删除同一形态：一个 ref 表达「选中了哪一行」）。 */
const skillsTarget = ref<InstanceAgent | null>(null);

// ---- 主体详情（D-1941 作废 task-191 Q2「instance 层只读」；写分区见抽屉传参） ----------------
// task-955：用户 2026-11-24 要求「智能体配置要能配」⇒ 实例层详情抽屉开放 model / delegation /
// hooks 三区。写动作走 `PATCH /api/v1/instance/agent-principals/{id}`（抽屉内按 ownership 选前缀）。
// memory 仍归宿主面持有 —— 不在此开第二个写入口，所以 editableSections 里没有 memory。
const detailTarget = ref<InstanceAgent | null>(null);
const detailOpen = ref(false);

const detailPrincipal = computed<AgentPrincipalDetail | null>(() => {
    const agent = detailTarget.value;
    if (!agent) return null;
    return {
        principalId: agent.id,
        name: agent.name,
        ownership: "INSTANCE",
        templateName: agent.templateName,
        createdAt: agent.createdAt ?? "",
        disabled: agent.disabled,
        defaultModelProvider: agent.modelProvider,
        defaultModelName: agent.modelName,
        allowedModels: agent.allowedModels,
        hooks: agent.hooks ?? null,
        contextPolicy: agent.contextPolicy ?? null,
        delegationPolicy: agent.delegationPolicy ?? null,
        // task-974 / R35: the persona is editable on this panel only (see editable-sections).
        systemPrompt: agent.systemPrompt ?? null,
    };
});

function openDetail(agent: InstanceAgent): void {
    detailTarget.value = agent;
    detailOpen.value = true;
}

/**
 * 抽屉分区保存的回执就地并入行数据（task-955；写后失效口径同 task-937：不整表重拉、
 * 不要求刷新）。抽屉 echo 的是持久化值，所以这里只覆盖它显式给出的键。
 */
function onDetailChanged(patch: Partial<AgentPrincipalDetail> & { principalId: string }): void {
    const index = agents.value.findIndex((agent) => agent.id === patch.principalId);
    if (index < 0) return;
    const row = agents.value[index]!;
    const merged: InstanceAgent = {
        ...row,
        // 行投影的字段名是 modelProvider/modelName，抽屉 patch 用的是契约名 defaultModel*。
        modelProvider:
            patch.defaultModelProvider === undefined
                ? row.modelProvider
                : patch.defaultModelProvider,
        modelName: patch.defaultModelName === undefined ? row.modelName : patch.defaultModelName,
        allowedModels: normalizeModelWhitelist(
            patch.allowedModels === undefined ? row.allowedModels : patch.allowedModels,
        ),
        hooks: patch.hooks === undefined ? row.hooks : patch.hooks,
        contextPolicy: patch.contextPolicy === undefined ? row.contextPolicy : patch.contextPolicy,
        delegationPolicy:
            patch.delegationPolicy === undefined ? row.delegationPolicy : patch.delegationPolicy,
        systemPrompt: patch.systemPrompt === undefined ? row.systemPrompt : patch.systemPrompt,
    };
    agents.value[index] = merged;
    if (detailTarget.value?.id === patch.principalId) detailTarget.value = merged;
}

const countLabel = computed(() =>
    t("settings.platformAgentScope.count", { count: agents.value.length }),
);

function formatTime(iso: string | null): string {
    if (!iso) return "—";
    const date = new Date(iso);
    if (Number.isNaN(date.getTime())) return "—";
    return new Intl.DateTimeFormat(locale.value, { dateStyle: "medium" }).format(date);
}

async function load(): Promise<void> {
    loading.value = true;
    loadCause.value = null;
    try {
        const payload = await listInstanceAgents();
        agents.value = payload.agents;
    } catch (cause) {
        loadCause.value = cause;
        logger.warn("Failed to load instance agents", cause);
    } finally {
        loading.value = false;
    }
}

function openCreate(): void {
    createOpen.value = true;
}

/** 读面只受「已登录」约束（CP `:74-75`），所以不再等能力位到达才取数。 */
watch(
    () => auth.isAuthenticated,
    (authenticated) => {
        if (!authenticated) return;
        // task-401：写面判据是**动作原子** `MANAGE_AGENT_PRINCIPALS`，它来自 `/me/permissions`
        // 投影。资源区这条路由（`/resources/agents?layer=INSTANCE`）上**没有别的组件拉它**
        // ⇒ 面板不自取就永远停在「缺原子」禁用态，真管理员也点不动（`D-1136` 死路）。
        // 与 `SkillsPanel` / `CredentialsPanel` 同形：自取投影，幂等 + 单飞由 store 保证。
        void auth.ensureSelfPermissions();
        void load();
    },
    { immediate: true },
);
</script>

<template>
    <section data-testid="instance-agents-panel" class="space-y-4">
        <template v-if="auth.isAuthenticated">
            <header class="flex flex-wrap items-center justify-between gap-2">
                <div class="min-w-0">
                    <h2 class="text-base font-medium" data-testid="instance-agents-heading">
                        {{ t("settings.instanceResources.agents.title") }}
                    </h2>
                    <p class="mt-1 text-xs leading-5 text-muted-foreground">
                        {{ t("settings.instanceResources.agents.subtitle") }}
                        <RouterLink :to="{ name: 'org-members' }" class="font-medium underline">
                            {{ t("settings.instanceResources.agents.orgMembersLink") }}
                        </RouterLink>
                    </p>
                </div>
                <div class="flex items-center gap-2">
                    <span class="text-xs text-muted-foreground">{{ countLabel }}</span>
                    <Button
                        data-testid="instance-agents-create"
                        :disabled="!canWrite"
                        :title="writeGateTitle"
                        @click="openCreate"
                    >
                        <Plus class="size-4" aria-hidden="true" />
                        {{ t("settings.instanceResources.agents.createCta") }}
                    </Button>
                </div>
            </header>

            <!-- 无动作原子 ⇒ **disabled 不隐藏**（先例口径 `components/resources/ResourceLayerTabs.vue:74`）：
                 隐藏会让人以为产品没这个能力，而 CP 说的是「你没这个原子」。 -->
            <p
                v-if="writeGateState !== 'allowed'"
                data-testid="instance-agents-write-disabled"
                :data-gate-state="writeGateState"
                class="rounded-md border border-border bg-muted/40 px-3 py-2 text-xs text-muted-foreground"
            >
                <template v-if="writeGateState === 'loading'">
                    {{ t("settings.instanceResources.writeGateLoading") }}
                </template>
                <template v-else-if="writeGateState === 'error'">
                    {{ t("settings.instanceResources.writeGateError") }}
                    <Button
                        data-testid="instance-agents-write-gate-retry"
                        variant="link"
                        size="sm"
                        class="h-auto p-0 align-baseline text-xs"
                        @click="retryWriteGate"
                    >
                        {{ t("settings.instanceResources.writeGateRetry") }}
                    </Button>
                </template>
                <template v-else>
                    {{ t("settings.instanceResources.writeAtomMissing", { atom: writeAtom }) }}
                </template>
            </p>

            <SettingsErrorSurface :cause="loadCause" :retry="load" />

            <div
                v-if="loading"
                data-testid="instance-agents-loading"
                class="space-y-2"
                aria-busy="true"
            >
                <Skeleton v-for="row in 3" :key="row" class="h-11 w-full rounded-md" />
            </div>

            <Empty v-else-if="!agents.length && !loadCause" data-testid="instance-agents-empty">
                <EmptyHeader>
                    <EmptyMedia variant="icon">
                        <Bot class="size-4" aria-hidden="true" />
                    </EmptyMedia>
                    <EmptyTitle>{{ t("settings.instanceResources.agents.emptyTitle") }}</EmptyTitle>
                    <EmptyDescription>
                        {{ t("settings.instanceResources.agents.emptyBody") }}
                    </EmptyDescription>
                    <p class="text-xs text-muted-foreground">
                        <RouterLink :to="{ name: 'org-members' }" class="font-medium underline">
                            {{ t("settings.instanceResources.agents.orgMembersLink") }}
                        </RouterLink>
                    </p>
                </EmptyHeader>
                <EmptyContent>
                    <Button
                        data-testid="instance-agents-empty-create"
                        :disabled="!canWrite"
                        :title="writeGateTitle"
                        @click="openCreate"
                    >
                        <Plus class="size-4" aria-hidden="true" />
                        {{ t("settings.instanceResources.agents.emptyCta") }}
                    </Button>
                </EmptyContent>
            </Empty>

            <InstanceAgentsTable
                v-else-if="agents.length"
                :agents="agents"
                :can-write="canWrite"
                :write-gate-title="writeGateTitle"
                :format-time="formatTime"
                @details="openDetail"
                @edit="(agent) => (editTarget = agent)"
                @skills="(agent) => (skillsTarget = agent)"
                @remove="(agent) => (deleteTarget = agent)"
            />

            <InstanceAgentCreateDialog v-model:open="createOpen" @created="load" />

            <InstanceAgentEditDialog v-model:agent="editTarget" @updated="load" />

            <!-- task-402：实例档技能绑定（列/绑/解绑）。组件自足取数，权限由入口按钮的写门管。 -->
            <InstanceAgentSkillsDialog
                :open="skillsTarget !== null"
                :principal="skillsTarget ? { id: skillsTarget.id, name: skillsTarget.name } : null"
                @update:open="(open: boolean) => !open && (skillsTarget = null)"
            />

            <InstanceAgentDeleteDialog v-model:target="deleteTarget" @deleted="load" />
        </template>
    </section>

    <AgentPrincipalDetailDrawer
        v-model:open="detailOpen"
        :principal="detailPrincipal"
        :workspace-id="null"
        :editable-sections="['persona', 'model', 'delegation', 'hooks']"
        :exec-toggle="true"
        :exec-toggle-editable="canWrite"
        @changed="onDetailChanged"
    />
</template>
