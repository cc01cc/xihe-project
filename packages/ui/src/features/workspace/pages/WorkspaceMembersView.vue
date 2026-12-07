<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from "vue";
import { useRoute } from "vue-router";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { useAuthStore } from "../../../stores/auth";
import {
    api,
    ApiError,
    type AgentRoleBinding,
    type AgentSkillBinding,
    type ApiWorkspaceMember,
    type MemberAssignableRole,
    type WorkspaceAgentBinding,
} from "../../../composables/api";
import { formatDateTime } from "../../../lib/dateFormat";
import { logger } from "../../../lib/logger";
import { withErrorCode } from "../../../lib/errorMessages";
import DataTable from "../../../components/ui/table/DataTable.vue";
import { useTableState, type TableColumn } from "../../../composables/useTableState";
import { Button } from "../../../components/ui/button";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../../components/ui/select";
import AlertDialog from "../../../components/ui/alert-dialog/AlertDialog.vue";
import AlertDialogContent from "../../../components/ui/alert-dialog/AlertDialogContent.vue";
import AlertDialogHeader from "../../../components/ui/alert-dialog/AlertDialogHeader.vue";
import AlertDialogTitle from "../../../components/ui/alert-dialog/AlertDialogTitle.vue";
import AlertDialogDescription from "../../../components/ui/alert-dialog/AlertDialogDescription.vue";
import AlertDialogFooter from "../../../components/ui/alert-dialog/AlertDialogFooter.vue";
import AlertDialogCancel from "../../../components/ui/alert-dialog/AlertDialogCancel.vue";
import WorkspaceAgentsPanel from "../components/WorkspaceAgentsPanel.vue";
import WorkspaceMembersPanel from "../components/WorkspaceMembersPanel.vue";
import AgentCapSnapshotSection from "../components/agents/AgentCapSnapshotSection.vue";
import AgentCapEditorSection from "../components/agents/AgentCapEditorSection.vue";
import AgentMemoryPartitions from "../components/agents/AgentMemoryPartitions.vue";
import AgentDelegatedSection from "../components/agents/AgentDelegatedSection.vue";
import MemberPermissionDefaultsDialog from "../components/MemberPermissionDefaultsDialog.vue";

/**
 * PLAN-0773 M4-3（task-236）：成员从设置页 tab 提升为**工作区一级页**（order 45）。
 * CP 权威：本页只呈现与发起写请求，不缓存、不做乐观更新。
 *
 * <p>task-1410 N1（用户 2026-11-28 裁 (a)）：不再有「成员 / 智能体」两个 tab —— 契约里
 * human 与 agent_principal 本就是一张表（`member_kind` 区分）。</p>
 *
 * <p>task-1561（用户 2026-11-29 走查批注 1/3/4）：1410 的「合并」此前只落地了「没有 tab」，
 * 模板仍是「人类区块 + 智能体区块」两套容器、两种行形态。本页现在才把两套列表真正合成
 * **一份 `DataTable`**：人类行与智能体行是同一张表的两种 `kind`，区块标题与卡片内标题删除，
 * 智能体的工作区维度内容改为**行内展开区**。主体维度四项（详情/角色/技能/停用）按裁定丁
 * 只读展示 + 纯链接到 `/members`，不在本页编辑。</p>
 *
 * <p>`canViewMembers === false`（VIEWER）时不渲染成员表（PLAN-0565 裁定 #2 的三态：
 * `undefined` 未解析照常挂载，表单禁用、节点不抖动）。</p>
 */
const route = useRoute(),
    auth = useAuthStore();
const { t } = useI18n();

const workspaceId = computed(() => String(route.params.workspaceId ?? "").trim());

/** task-1409 深链 `?agent=<pid>`：工作区页既有落点，交给智能体面板展开目标主体。 */
const agentFromQuery = computed<string | null>(() => {
    const value = route.query.agent;
    return typeof value === "string" && value.length > 0 ? value : null;
});

// 与设置页 tab 时代同一份 readonly 推导：角色未解析 = undefined（表单首帧禁用），
// 解析后 EDITOR 只读、OWNER 可管理。
const panelReadonly = computed(() =>
    auth.workspace?.workspaceRole === undefined ? undefined : !auth.canManageWorkspace,
);

/**
 * task-470：管理面判据读的是 `/me/permissions` 原子投影，而启动路径只加载 `capabilities`。
 * 成员页此前不加载投影，于是直连或刷新本页的真实 OWNER 也拿到只读面板。这里与
 * `DataControlsView` 同形：单飞、失败 fail-closed，不新增契约、不改判据。
 */
onMounted(() => {
    void auth.ensureSelfPermissions();
});

/* ------------------------------------------------------------------ 人类读面 */
const members = ref<ApiWorkspaceMember[]>([]),
    membersLoading = ref(false),
    membersError = ref(""),
    membersErrorCode = ref(""),
    roleBusyUserIds = ref<Set<string>>(new Set());

function memberMessage(cause: unknown, fallbackKey: string): string {
    const code = cause instanceof ApiError ? cause.problem.code : "";
    if (code === "USER_NOT_FOUND") return t("workspace.membersUserNotFound");
    if (code === "MEMBER_ALREADY_EXISTS") return t("workspace.membersAlreadyExists");
    if (code === "LAST_OWNER") return t("workspace.membersLastOwner");
    if (code === "WORKSPACE_FORBIDDEN" || code === "WORKSPACE_READ_ONLY") {
        return t("workspace.membersForbidden");
    }
    return t(fallbackKey);
}

function errorCodeOf(cause: unknown): string {
    return cause instanceof ApiError ? cause.problem.code : "";
}

function roleLabel(role: ApiWorkspaceMember["role"]): string {
    return t(
        role === "OWNER"
            ? "workspace.membersRoleOwner"
            : role === "EDITOR"
              ? "workspace.membersRoleEditor"
              : "workspace.membersRoleViewer",
    );
}

const ownerCount = computed(() => members.value.filter((m) => m.role === "OWNER").length);

function isRoleLocked(member: ApiWorkspaceMember): boolean {
    // OWNER 行不能经 API 升降级（ruling #4 暂缓所有权转移）；唯一所有者也不能被移除（spec §4）。
    return member.role === "OWNER";
}

function isRemovalLocked(member: ApiWorkspaceMember): boolean {
    return member.role === "OWNER" && ownerCount.value <= 1;
}

async function loadMembers() {
    if (!workspaceId.value) return;
    membersLoading.value = true;
    membersError.value = "";
    membersErrorCode.value = "";
    try {
        members.value = await api.listWorkspaceMembers(workspaceId.value);
    } catch (cause) {
        logger.warn("Failed to load workspace members", cause);
        membersError.value = memberMessage(cause, "workspace.membersLoadFailed");
        membersErrorCode.value = errorCodeOf(cause);
    } finally {
        membersLoading.value = false;
    }
}

async function handleRoleChange(member: ApiWorkspaceMember, role: MemberAssignableRole) {
    if (panelReadonly.value || isRoleLocked(member) || role === member.role) return;
    if (roleBusyUserIds.value.has(member.userId)) return;
    const next = new Set(roleBusyUserIds.value);
    next.add(member.userId);
    roleBusyUserIds.value = next;
    try {
        await api.updateWorkspaceMemberRole(workspaceId.value, member.userId, role);
        toast.success(t("workspace.membersRoleUpdated"));
        await loadMembers();
    } catch (cause) {
        logger.warn("Failed to update member role", cause);
        const message = withErrorCode(
            memberMessage(cause, "workspace.membersActionFailed"),
            errorCodeOf(cause),
        );
        toast.error(message);
    } finally {
        const settled = new Set(roleBusyUserIds.value);
        settled.delete(member.userId);
        roleBusyUserIds.value = settled;
    }
}

/* ------------------------------------------------------------------ 智能体读面 */
/**
 * 智能体状态仍由 `WorkspaceAgentsPanel` 持有（task-1098 的拆法，写域外文件不改）；
 * 本页通过它的 `expose` 读状态、调动作，并在合并表里按行渲染。
 */
const agentsPanelRef = ref<{ panel: WorkspaceAgentsPanelReactive } | null>(null);
const membersPanelRef = ref<InstanceType<typeof WorkspaceMembersPanel> | null>(null);
const agentsPanel = computed(() => agentsPanelRef.value?.panel ?? null);
const agentRows = computed<WorkspaceAgentBinding[]>(() => agentsPanel.value?.agents ?? []);
const agentsLoading = computed(() => agentsPanel.value?.loading ?? false);

type WorkspaceAgentsPanelReactive =
    import("../composables/useWorkspaceAgentsPanel").WorkspaceAgentsPanelReactive;

/* ------------------------------------------------------------------ 合并行模型 */
type MemberRowKind = "human" | "agent";

interface MemberRow {
    key: string;
    kind: MemberRowKind;
    name: string;
    secondary: string;
    /** 人类 = 工作区角色；智能体 = 工作区上限来源（继承/显式）。 */
    role: string;
    isDefault: boolean;
    disabled: boolean;
    bound: boolean;
    joinedAt: string;
    human: ApiWorkspaceMember | null;
    agent: WorkspaceAgentBinding | null;
}

function agentRoleLabel(agent: WorkspaceAgentBinding): string {
    return agent.capSource === "explicit"
        ? t("workspace.agentCapExplicit")
        : t("workspace.agentCapInherit");
}

const rows = computed<MemberRow[]>(() => [
    ...members.value.map<MemberRow>((member) => ({
        key: "human:" + member.userId,
        kind: "human",
        name: member.username,
        secondary: [member.name, member.email].filter((part) => !!part).join(" · "),
        role: roleLabel(member.role),
        isDefault: false,
        disabled: false,
        bound: true,
        joinedAt: formatDateTime(member.createdAt),
        human: member,
        agent: null,
    })),
    ...agentRows.value.map<MemberRow>((agent) => ({
        key: "agent:" + agent.principalId,
        kind: "agent",
        name: agent.name,
        secondary: agent.templateName ?? t("workspace.defaultAgentTemplate"),
        role: agentRoleLabel(agent),
        isDefault: agent.isDefault === true,
        disabled: agent.disabled === true,
        bound: agent.bound !== false,
        joinedAt: formatDateTime(agent.createdAt),
        human: null,
        agent,
    })),
]);

const columns = computed<TableColumn<MemberRow>[]>(() => [
    {
        key: "name",
        label: t("orgMembers.colName"),
        sortable: true,
        sortValue: (row) => row.name.toLocaleLowerCase(),
    },
    { key: "kind", label: t("orgMembers.colKind"), sortValue: (row) => row.kind },
    {
        key: "role",
        label: t("orgMembers.colRole"),
        sortable: true,
        sortValue: (row) => row.role,
    },
    {
        key: "joined",
        label: t("workspace.agentCreatedAt"),
        sortable: true,
        sortValue: (row) => row.joinedAt,
    },
    { key: "actions", label: t("orgMembers.colActions"), align: "end" },
]);

const table = useTableState<MemberRow>({
    rows,
    columns,
    rowKey: (row) => row.key,
});

/* ------------------------------------------------------------------ 展开态 */
const expandedKeys = ref<Set<string>>(new Set());

function toggleExpanded(row: MemberRow): void {
    const next = new Set(expandedKeys.value);
    if (next.has(row.key)) {
        next.delete(row.key);
    } else {
        next.add(row.key);
        if (row.agent) {
            void ensureSkills(row.agent);
            void ensureRoles(row.agent);
        }
    }
    expandedKeys.value = next;
}

/* ------------------------------------------------------------------ 移除确认 */
const removeTarget = ref<ApiWorkspaceMember | null>(null),
    removing = ref(false),
    removeError = ref("");

function askRemove(member: ApiWorkspaceMember) {
    if (panelReadonly.value || isRemovalLocked(member)) return;
    removeError.value = "";
    removeTarget.value = member;
}

async function handleRemove() {
    const target = removeTarget.value;
    if (!target || removing.value || panelReadonly.value) return;
    removing.value = true;
    removeError.value = "";
    try {
        await api.removeWorkspaceMember(workspaceId.value, target.userId);
        toast.success(t("workspace.membersRemoved"));
        removeTarget.value = null;
        await loadMembers();
    } catch (cause) {
        logger.warn("Failed to remove workspace member", cause);
        const message = withErrorCode(
            memberMessage(cause, "workspace.membersActionFailed"),
            errorCodeOf(cause),
        );
        removeError.value = message;
        toast.error(message);
    } finally {
        removing.value = false;
    }
}

onMounted(() => {
    void loadMembers();
});

/* --------------------------------------------- 主体维度：只读技能列表（裁定丙） */
interface SkillPanelState {
    state: "idle" | "loading" | "ready" | "failed";
    rows: AgentSkillBinding[];
    error: string;
}

const skillPanels = reactive<Record<string, SkillPanelState>>({});

function skillPanel(principalId: string): SkillPanelState {
    return (skillPanels[principalId] ??= { state: "idle", rows: [], error: "" });
}

/** 展开时按需读一次技能绑定；只读呈现，写入入口在 `/members`。 */
async function ensureSkills(agent: WorkspaceAgentBinding): Promise<void> {
    const panel = skillPanel(agent.principalId);
    if (panel.state === "loading" || panel.state === "ready") return;
    panel.state = "loading";
    panel.error = "";
    try {
        panel.rows = await api.getAgentSkills(workspaceId.value, agent.principalId);
        panel.state = "ready";
    } catch (cause) {
        logger.warn("Failed to load agent skills", cause);
        panel.error = withErrorCode(t("workspace.agentRbacFailed"), errorCodeOf(cause));
        panel.state = "failed";
    }
}

const roles = ref<Record<string, AgentRoleBinding[]>>({});

async function ensureRoles(agent: WorkspaceAgentBinding): Promise<void> {
    if (roles.value[agent.principalId]) return;
    try {
        const roleBindings = await api.getAgentRoles(workspaceId.value, agent.principalId);
        roles.value = { ...roles.value, [agent.principalId]: roleBindings };
    } catch (cause) {
        logger.warn("Failed to load agent roles", cause);
    }
}

/**
 * task-44 / D-1440：深链进来的主体要展开成「点一下会得到的样子」。
 * 必须同时 watch 行数据：列表是异步到位的，只在 query 变化时判会在空列表上直接返回，
 * 于是「页面对了、什么都没展开」。
 */
watch(
    [agentFromQuery, agentRows],
    ([target]) => {
        if (!target) return;
        const key = "agent:" + target;
        const agent = agentRows.value.find((entry) => entry.principalId === target);
        if (!agent) return;
        if (expandedKeys.value.has(key)) return;
        expandedKeys.value = new Set([...expandedKeys.value, key]);
        void ensureSkills(agent);
        void ensureRoles(agent);
    },
    { immediate: true },
);

function rowAttrs(row: MemberRow): Record<string, string> {
    return row.agent
        ? { "data-testid": `workspace-agent-${row.agent.principalId}` }
        : { "data-testid": "ws-members-row" };
}

function rowExpandedTestId(row: MemberRow): string {
    return row.agent
        ? `workspace-agent-expanded-${row.agent.principalId}`
        : `member-expanded-${row.key}`;
}

const permissionDefaultsTarget = ref<{
    principalKind: "HUMAN" | "AGENT";
    principalId: string;
    name: string;
} | null>(null);

/**
 * task-1942 P1-01：空态主行动落到加人表单时，先把它滚进视口再聚焦。
 * 修前这段只调 `focusAddInput()`：输入框在 1481px 成员表之后，`focus()` 只能命中
 * 外层未命名的滚动 DIV（`scrollIntoView` 命中的是 DIV，不是按钮/输入框）。
 * 这里显式滚动页面自己的路由滚动器（`workspace-route-viewport`），让 390 首屏也能
 * 把「添加第一个成员」变成可执行动作，而不是把用户留在一条无反馈的按钮上。
 */
function focusAddMemberInput(): void {
    const input = membersPanelRef.value?.addInputElement?.();
    input?.scrollIntoView({ block: "nearest", behavior: "smooth" });
    membersPanelRef.value?.focusAddInput();
}

function openPermissionDefaults(row: MemberRow): void {
    if (panelReadonly.value !== false) return;
    if (row.human) {
        permissionDefaultsTarget.value = {
            principalKind: "HUMAN",
            principalId: row.human.userId,
            name: row.name,
        };
        return;
    }
    if (row.agent) {
        permissionDefaultsTarget.value = {
            principalKind: "AGENT",
            principalId: row.agent.principalId,
            name: row.name,
        };
    }
}
</script>

<template>
    <section class="min-h-full min-w-0 max-w-full" data-testid="workspace-members-page">
        <header class="border-b">
            <div class="mx-auto w-full max-w-6xl px-6 pt-4 pb-3">
                <!-- 全屏只剩这一层标题（task-1561 要求 2：区块标题与卡片内标题都删除）。 -->
                <h1
                    data-testid="workspace-members-title"
                    class="text-2xl leading-tight font-semibold tracking-tight"
                >
                    {{ t("workspaceNav.members") }}
                </h1>
                <p class="mt-1 max-w-3xl text-sm text-muted-foreground">
                    {{ t("workspace.membersPageDesc") }}
                </p>
            </div>
        </header>
        <div class="mx-auto w-full min-w-0 max-w-6xl px-6 py-6">
            <!--
                task-1942 P1-01：加人表单必须在成员表之前。修前它排在 1481px 高的成员表
                之后：390×844 首屏 `Add Member` 在 y=1408.5，指针到不了，页面 scrollHeight
                仍只有 844（滚动发生在外层未命名的 DIV）。把同一份表单提到首屏并保持
                成员表在下，既保留「识别成员 → 看角色 → 操作」的主序，也让新增动作无需
                先滚过整张表。
            -->
            <div class="mb-4 border-b pb-4 md:mb-6 md:pb-6" data-testid="ws-members-add-region">
                <WorkspaceMembersPanel
                    ref="membersPanelRef"
                    :workspace-id="workspaceId"
                    :readonly="panelReadonly"
                    @added="loadMembers()"
                />
            </div>
            <!--
                task-1561：一份合并的成员表。`workspace-members-list` 保留原 testid 作为整张表的容器；
                「类型」列由列定义给出（不再有外层手写的 list-header 行）。
                `?agent=<pid>` 仍由本页展开该主体的行内区；`/members` 的深链是 task-1574。
            -->
            <div v-if="auth.canViewMembers !== false" data-testid="workspace-members-list">
                <WorkspaceAgentsPanel
                    ref="agentsPanelRef"
                    :key="workspaceId"
                    :workspace-id="workspaceId"
                    :expand-principal-id="agentFromQuery"
                />

                <p
                    v-if="membersError"
                    class="mb-3 rounded-md border border-destructive/40 px-3 py-2 text-sm text-destructive"
                    data-testid="ws-members-error"
                >
                    {{ t("common.error") }}: {{ membersError }}
                    <span
                        v-if="membersErrorCode"
                        class="ml-2 text-xs"
                        data-testid="ws-members-error-code"
                    >
                        {{ t("workspace.membersErrorCode") }}: {{ membersErrorCode }}
                    </span>
                    <Button
                        variant="outline"
                        size="sm"
                        class="mt-2"
                        data-testid="ws-members-error-retry"
                        @click="loadMembers()"
                    >
                        {{ t("workspace.membersRetry") }}
                    </Button>
                </p>

                <DataTable
                    :rows="table.rows.value"
                    :columns="columns"
                    :row-key="(row: MemberRow) => row.key"
                    :loading="membersLoading || agentsLoading"
                    :loading-text="t('workspace.membersLoading')"
                    :empty-text="t('workspace.membersEmptyHint')"
                    empty-test-id="ws-members-empty"
                    table-test-id="workspace-members-table"
                    :table-label="t('workspace.membersTitle')"
                    :sort-key="table.sortKey.value"
                    :sort-direction="table.sortDirection.value"
                    :row-attrs="rowAttrs"
                    :expanded-keys="expandedKeys"
                    :row-expanded-test-id="rowExpandedTestId"
                    table-class="w-full text-sm max-md:block"
                    body-cell-class="px-4 py-2 max-md:block max-md:w-full max-md:px-0 max-md:py-1"
                    row-class="max-md:mb-3 max-md:rounded-lg max-md:border max-md:p-3"
                    table-wrapper-class="overflow-x-auto rounded-lg border max-md:overflow-visible max-md:rounded-none max-md:border-0"
                    @sort="table.toggleSort"
                >
                    <template #empty>
                        <div class="space-y-2" data-testid="ws-members-empty-state">
                            <p class="font-medium text-foreground">
                                {{ t("workspace.membersEmptyTitle") }}
                            </p>
                            <p>{{ t("workspace.membersEmptyHint") }}</p>
                            <Button
                                v-if="panelReadonly === false"
                                type="button"
                                size="sm"
                                data-testid="ws-members-empty-action"
                                @click="focusAddMemberInput"
                            >
                                {{ t("workspace.membersEmptyAction") }}
                            </Button>
                            <p
                                v-else-if="panelReadonly === true"
                                class="text-xs"
                                data-testid="ws-members-empty-readonly"
                            >
                                {{ t("workspace.membersReadOnlyHint") }}
                            </p>
                            <p v-else class="text-xs" data-testid="ws-members-empty-permissions">
                                {{ t("common.loading") }}
                            </p>
                        </div>
                    </template>

                    <template #cell-name="{ row }">
                        <div class="min-w-0">
                            <span class="mb-1 block text-xs text-muted-foreground md:hidden">
                                {{ t("orgMembers.colName") }}
                            </span>
                            <div class="flex flex-wrap items-center gap-1.5">
                                <button
                                    v-if="row.agent"
                                    type="button"
                                    class="truncate text-left font-medium underline-offset-2 hover:underline"
                                    :data-testid="`workspace-agent-expand-${row.agent.principalId}`"
                                    :aria-expanded="expandedKeys.has(row.key)"
                                    :aria-controls="`workspace-agent-expanded-${row.agent.principalId}`"
                                    @click="toggleExpanded(row)"
                                >
                                    {{ row.name }}
                                </button>
                                <span v-else class="max-md:break-words font-medium md:truncate">{{
                                    row.name
                                }}</span>
                                <span
                                    v-if="row.agent && row.isDefault"
                                    class="rounded border border-primary/40 px-1.5 py-0.5 text-xs text-primary"
                                    :data-testid="`workspace-agent-default-badge-${row.agent.principalId}`"
                                >
                                    {{ t("workspaceAgents.defaultBadge") }}
                                </span>
                                <span
                                    v-if="row.agent && row.disabled"
                                    class="rounded border border-destructive/40 px-1.5 py-0.5 text-xs text-destructive"
                                    :data-testid="`agent-disabled-badge-${row.agent.principalId}`"
                                >
                                    {{ t("workspace.agentDisabledBadge") }}
                                </span>
                                <span
                                    v-if="row.agent && !row.bound"
                                    class="rounded border border-amber-500/40 px-1.5 py-0.5 text-xs text-amber-600"
                                    :data-testid="`agent-unbound-badge-${row.agent.principalId}`"
                                >
                                    {{ t("workspace.agentUnboundBadge") }}
                                </span>
                            </div>
                            <div
                                class="max-md:break-words text-xs text-muted-foreground md:truncate"
                                :title="row.secondary"
                            >
                                {{ row.secondary || "—" }}
                            </div>
                        </div>
                    </template>

                    <template #cell-kind="{ row }">
                        <span class="mb-1 block text-xs text-muted-foreground md:hidden">
                            {{ t("orgMembers.colKind") }}
                        </span>
                        <span
                            class="rounded bg-muted px-1.5 py-0.5 text-xs text-foreground"
                            :data-testid="`workspace-members-kind-${row.key}`"
                        >
                            {{
                                row.kind === "human"
                                    ? t("orgMembers.kindHuman")
                                    : t("orgMembers.kindAgent")
                            }}
                        </span>
                    </template>

                    <template #cell-role="{ row }">
                        <span class="mb-1 block text-xs text-muted-foreground md:hidden">
                            {{ t("orgMembers.colRole") }}
                        </span>
                        <!-- 人类行的角色即工作区角色，可在此改为 EDITOR/VIEWER（既有裁定保留）。 -->
                        <div v-if="row.human" class="flex flex-wrap items-center gap-2">
                            <span class="text-xs">{{ row.role }}</span>
                            <Select
                                v-if="!panelReadonly && !isRoleLocked(row.human)"
                                :model-value="row.human.role"
                                :disabled="roleBusyUserIds.has(row.human.userId)"
                                @update:model-value="
                                    (value) =>
                                        row.human &&
                                        handleRoleChange(
                                            row.human,
                                            String(value) as MemberAssignableRole,
                                        )
                                "
                            >
                                <SelectTrigger
                                    class="w-28 text-xs border rounded px-2 py-1 bg-background disabled:opacity-50"
                                    :data-testid="`ws-members-role-${row.human.userId}`"
                                >
                                    <SelectValue />
                                </SelectTrigger>
                                <SelectContent>
                                    <SelectItem
                                        v-for="role in ['EDITOR', 'VIEWER']"
                                        :key="role"
                                        :value="role"
                                    >
                                        {{ roleLabel(role) }}
                                    </SelectItem>
                                </SelectContent>
                            </Select>
                            <!-- OWNER 行不渲染空 Select（既有裁定：没有 OWNER 选项的空白控件是坏控件）。 -->
                        </div>
                        <span v-else class="text-xs text-muted-foreground">{{ row.role }}</span>
                    </template>

                    <template #cell-joined="{ row }">
                        <span class="mb-1 block text-xs text-muted-foreground md:hidden">
                            {{ t("workspace.agentCreatedAt") }}
                        </span>
                        <span class="text-xs text-muted-foreground">{{ row.joinedAt }}</span>
                    </template>

                    <template #cell-actions="{ row }">
                        <span class="mb-1 block text-xs text-muted-foreground md:hidden">
                            {{ t("orgMembers.colActions") }}
                        </span>
                        <div
                            class="flex flex-wrap items-center justify-end gap-2 max-md:justify-start"
                        >
                            <Button
                                v-if="panelReadonly !== true"
                                variant="outline"
                                size="sm"
                                :disabled="panelReadonly !== false"
                                :data-testid="`ws-members-permission-defaults-${
                                    row.human?.userId ?? row.agent?.principalId
                                }`"
                                @click="openPermissionDefaults(row)"
                            >
                                {{ t("workspace.memberPermissionDefaultAction") }}
                            </Button>
                            <template v-if="row.human">
                                <Button
                                    v-if="!panelReadonly"
                                    variant="outline"
                                    size="sm"
                                    :data-testid="`ws-members-remove-${row.human.userId}`"
                                    :disabled="
                                        isRemovalLocked(row.human) ||
                                        roleBusyUserIds.has(row.human.userId)
                                    "
                                    :title="
                                        isRemovalLocked(row.human)
                                            ? t('workspace.membersLastOwner')
                                            : undefined
                                    "
                                    @click="askRemove(row.human)"
                                >
                                    {{ t("workspace.membersRemove") }}
                                </Button>
                            </template>
                            <template v-else>
                                <Button
                                    v-if="row.agent?.bound !== false"
                                    variant="outline"
                                    size="sm"
                                    :data-testid="`workspace-agent-unbind-${row.agent?.principalId}`"
                                    :disabled="
                                        panelReadonly !== false ||
                                        agentsPanel?.saving === true ||
                                        agentsPanel?.canManageWorkspaceAgents !== true
                                    "
                                    @click="row.agent && agentsPanel?.unbind(row.agent)"
                                >
                                    {{
                                        agentsPanel?.unbindConfirmationId === row.agent?.principalId
                                            ? t("workspace.confirmAgentUnbind")
                                            : t("workspace.unbindAgent")
                                    }}
                                </Button>
                                <button
                                    type="button"
                                    class="text-xs text-muted-foreground underline"
                                    :data-testid="`workspace-agent-expand-toggle-${row.agent?.principalId}`"
                                    @click="toggleExpanded(row)"
                                >
                                    {{ t("workspace.agentCardTechnicalDetails") }}
                                </button>
                            </template>
                        </div>
                    </template>

                    <!-- 智能体的工作区维度与主体维度：行内展开区，不再是并列卡片。 -->
                    <template #row-expanded="{ row }">
                        <div
                            v-if="row.agent"
                            data-testid="ws-members-expanded-card"
                            class="space-y-3 py-2 max-md:my-2 max-md:rounded-lg max-md:border max-md:p-3"
                        >
                            <AgentCapSnapshotSection
                                v-if="
                                    agentsPanel &&
                                    agentsPanel.editingPrincipalId !== row.agent.principalId
                                "
                                :panel="agentsPanel"
                                :agent="row.agent"
                                :workspace-id="workspaceId"
                            />
                            <AgentCapEditorSection
                                v-else-if="agentsPanel"
                                :panel="agentsPanel"
                                :agent="row.agent"
                            />
                            <AgentMemoryPartitions
                                v-if="agentsPanel"
                                :panel="agentsPanel"
                                :agent="row.agent"
                                :workspace-id="workspaceId"
                            />
                            <AgentDelegatedSection
                                v-if="agentsPanel"
                                :panel="agentsPanel"
                                :agent="row.agent"
                            />

                            <!-- 主体维度：只读展示 + 纯链接（裁定丁：不引入深链协议）。 -->
                            <div class="space-y-2 border-t pt-3 text-xs">
                                <p class="font-medium">{{ t("workspace.agentRolesTitle") }}</p>
                                <p
                                    v-if="!roles[row.agent.principalId]"
                                    class="text-muted-foreground"
                                >
                                    {{ t("workspace.agentRbacLoading") }}
                                </p>
                                <ul
                                    v-else
                                    class="flex flex-wrap gap-1.5"
                                    :data-testid="`agent-roles-readonly-${row.agent.principalId}`"
                                >
                                    <li
                                        v-for="binding in roles[row.agent.principalId]"
                                        :key="binding.bindingId"
                                        class="rounded border px-1.5 py-0.5"
                                    >
                                        {{ binding.displayName || binding.name }}
                                    </li>
                                    <li
                                        v-if="roles[row.agent.principalId]?.length === 0"
                                        class="text-muted-foreground"
                                    >
                                        {{ t("workspace.agentRolesEmpty") }}
                                    </li>
                                </ul>

                                <p
                                    class="font-medium"
                                    :data-testid="`agent-skills-label-${row.agent.principalId}`"
                                >
                                    {{ t("workspace.agentSkillsTitle") }}
                                </p>
                                <p
                                    v-if="skillPanel(row.agent.principalId).state === 'loading'"
                                    class="text-muted-foreground"
                                >
                                    {{ t("workspace.agentRbacLoading") }}
                                </p>
                                <p
                                    v-else-if="skillPanel(row.agent.principalId).state === 'failed'"
                                    class="text-destructive"
                                    :data-testid="`agent-skills-failed-${row.agent.principalId}`"
                                >
                                    {{ skillPanel(row.agent.principalId).error }}
                                </p>
                                <ul
                                    v-else
                                    class="flex flex-wrap gap-1.5"
                                    :data-testid="`agent-skills-readonly-${row.agent.principalId}`"
                                >
                                    <li
                                        v-for="binding in skillPanel(row.agent.principalId).rows"
                                        :key="binding.bindingId"
                                        class="rounded border px-1.5 py-0.5"
                                    >
                                        {{ binding.name }}
                                    </li>
                                    <li
                                        v-if="
                                            skillPanel(row.agent.principalId).state === 'ready' &&
                                            skillPanel(row.agent.principalId).rows.length === 0
                                        "
                                        class="text-muted-foreground"
                                    >
                                        {{ t("workspace.agentSkillsEmpty") }}
                                    </li>
                                </ul>
                                <!-- 技能绑定是主体级能力，统一在组织成员详情里编辑。 -->
                                <p :data-testid="`agent-skills-edit-link-${row.agent.principalId}`">
                                    <router-link to="/members" class="text-primary underline">
                                        {{ t("workspace.agentCandidatesCreateLink") }}
                                    </router-link>
                                </p>
                            </div>
                        </div>
                    </template>
                </DataTable>
            </div>
        </div>

        <MemberPermissionDefaultsDialog
            :open="permissionDefaultsTarget !== null"
            :workspace-id="workspaceId"
            :principal-kind="permissionDefaultsTarget?.principalKind ?? 'HUMAN'"
            :principal-id="permissionDefaultsTarget?.principalId ?? ''"
            :member-name="permissionDefaultsTarget?.name ?? ''"
            :can-manage="panelReadonly === false"
            @update:open="
                (open: boolean) => {
                    if (!open) permissionDefaultsTarget = null;
                }
            "
            @saved="loadMembers()"
        />

        <AlertDialog
            :open="removeTarget !== null"
            @update:open="
                (v: boolean) => {
                    if (!v) removeTarget = null;
                }
            "
        >
            <AlertDialogContent data-testid="ws-members-remove-confirm" aria-modal="true">
                <AlertDialogHeader>
                    <AlertDialogTitle class="text-destructive">
                        {{ t("workspace.membersRemoveTitle") }}
                    </AlertDialogTitle>
                    <AlertDialogDescription>
                        {{ t("workspace.membersRemoveConfirmDesc") }}
                    </AlertDialogDescription>
                </AlertDialogHeader>
                <p v-if="removeError" class="text-sm text-destructive">{{ removeError }}</p>
                <AlertDialogFooter>
                    <AlertDialogCancel>{{ t("common.cancel") }}</AlertDialogCancel>
                    <Button
                        variant="destructive"
                        :disabled="removing"
                        data-testid="ws-members-remove-btn"
                        @click="() => void handleRemove()"
                    >
                        <LoaderCircle v-if="removing" class="mr-1 inline-block size-3" />
                        {{ t("workspace.membersRemoveConfirmBtn") }}
                    </Button>
                </AlertDialogFooter>
            </AlertDialogContent>
        </AlertDialog>
    </section>
</template>

<style scoped>
/**
 * DataTable 的展开行由组件内部按 `<tr>` 渲染，不带 rowClass；390px 主行已卡片化，
 * 展开内容由 `ws-members-expanded-card` 自带边框与内边距，不能继续是裸 `<td>`。
 */
@media (max-width: 767px) {
    :deep([data-testid="workspace-members-table"] thead) {
        display: none;
    }
    :deep([data-testid="workspace-members-table"] tbody) {
        display: block;
    }
    :deep([data-testid="workspace-members-table"] tr),
    :deep([data-testid="workspace-members-table"] td) {
        display: block;
        width: 100%;
        /* 全局 B 密集表格几何把 tr 钉成 32px；移动端卡片必须回到内容高度，否则后续表单会叠上来。 */
        height: auto;
        min-height: 0;
    }
}
</style>
