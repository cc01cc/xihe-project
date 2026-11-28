<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import { Trash2 } from "@lucide/vue";
import {
    api,
    ApiError,
    type ApiOrgUnitMember,
    type WorkspaceAgentEffectiveCap,
} from "../../../composables/api";
import { logger } from "../../../lib/logger";
import { Badge } from "../../../components/ui/badge";
import { Button } from "../../../components/ui/button";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../../components/ui/select";
import {
    Sheet,
    SheetContent,
    SheetDescription,
    SheetFooter,
    SheetHeader,
    SheetTitle,
} from "../../../components/ui/sheet";
import OrgMemberAccessSection from "./OrgMemberAccessSection.vue";
import OrgMemberAtomsSection from "./OrgMemberAtomsSection.vue";

/**
 * PLAN-0773 M3-3 / task-43：组织成员**详情面**（只读）。
 *
 * <p>三段**数据来源必须分开**，因为它们是三条不同的轴 —— 合并成一个「角色」字段是下一个人
 * 必然踩的坑（Lead 2026-11-15 裁定 ③「两段都在」）：</p>
 * <ol>
 *   <li>工作区成员角色 = `MemberView.role`（`GET /workspaces/{id}/members`，可由
 *       `PATCH /workspaces/{id}/members/{userId}` 改）；</li>
 *   <li>访问角色绑定 = `role_bindings`（`GET /bindings?scopeType=instance`，`MANAGE_ROLES` 门，
 *       实例级）—— 与 ① 是不同的授予轴；</li>
 *   <li>权限原子 = **可读**（task-1406 D1）：`GET /workspaces/{ws}/members/{userId}/effective-permissions`
 *       （task-52）一直存在，UI 此前零调用点是缺陷。旧注释引的「atoms are visible only through
 *       `/me/permissions`」约束的是**成员列表端点不内联权限**，不是系统级限制。
 *       原子由服务端求值，本页**禁止**从 ①② 推断原子。</li>
 * </ol>
 *
 * <p><b>所属单元的代价写清</b>（卡面裁定 ④）：本卡只显示成员**直接挂载**的单元
 * （`OrgUnitMemberView.orgUnitId` 自带，0 次额外请求）。往上到根需要逐级查询（每级 1 次），
 * 故**不推算链路**，并在界面上写明。</p>
 */
const props = defineProps<{
    member: ApiOrgUnitMember | null;
    open: boolean;
    /** 成员直接挂载单元的名字：调用方从树节点注册表解析；解析不到由调用方回退传 id。 */
    unitName: string;
    /** task-1474：写操作护栏；false 隐藏对应按钮，原因由 blockedReason 常驻显示。 */
    canChangeRole?: boolean;
    canRemove?: boolean;
    blockedReason?: string;
}>();
const emit = defineEmits<{
    "update:open": [boolean];
    /** task-136：写面已接真实契约 ⇒ 两个动作交给页面的写窗口（本抽屉不自己发请求）。 */
    "change-role": [member: ApiOrgUnitMember];
    remove: [member: ApiOrgUnitMember];
}>();

const { t } = useI18n();
/**
 * 段① 的代价上限，**写死并显示给用户**：逐个工作区拉成员表是 N 次请求、且每次都可能 403，
 * 不设上限就是一个打不完的面（卡面裁定 ④ 要求写清代价与上限）。
 */
const WORKSPACE_PROBE_CAP = 5;

type WorkspaceRoleRow = {
    workspaceId: string;
    workspaceName: string;
    role: string | null;
    denied: boolean;
};

const wsRows = ref<WorkspaceRoleRow[]>([]);
const wsChecked = ref(0);
const wsState = ref<"idle" | "loading" | "done" | "error">("idle");

async function loadWorkspaceRoles() {
    const member = props.member;
    if (!member || member.memberKind !== "human" || wsState.value === "loading") return;
    wsState.value = "loading";
    wsRows.value = [];
    wsChecked.value = 0;
    let workspaces;
    try {
        workspaces = await api.listWorkspaces();
    } catch (cause) {
        logger.warn("Failed to list workspaces for the member detail sheet: " + String(cause));
        wsState.value = "error";
        return;
    }
    for (const workspace of workspaces.slice(0, WORKSPACE_PROBE_CAP)) {
        wsChecked.value += 1;
        let row: WorkspaceRoleRow;
        try {
            const members = await api.listWorkspaceMembers(workspace.id);
            const hit = members.find((candidate) => candidate.userId === member.memberId);
            row = {
                workspaceId: workspace.id,
                workspaceName: workspace.name,
                role: hit?.role ?? null,
                denied: false,
            };
        } catch (cause) {
            // 逐个容错：某个工作区 403 不能把整段打成错误 —— 「无权查看」与「查不到」是两件事。
            logger.warn(
                "Failed to read members of workspace " + workspace.id + ": " + String(cause),
            );
            row = {
                workspaceId: workspace.id,
                workspaceName: workspace.name,
                role: null,
                denied: true,
            };
        }
        wsRows.value = [...wsRows.value, row];
    }
    wsState.value = "done";
}

/**
 * task-44（`D-1440` / A 方案）：**智能体的三段都不在本页**。
 *
 * <p>权限（`effective-cap`）要工作区路径参数、技能绑定的 scope 由工作区决定、记忆开关对
 * 工作区级主体缺上下文直接 409 ⇒ 它们只能在工作区里读。所以本页对智能体**不渲染第二份
 * 实现**，只做两件事：说明为什么不在本页，然后把人送到 `/workspace/{id}?agent=<pid>`。</p>
 *
 * <p><b>为什么用就地选择而不是二级弹层</b>：弹层要再套一层 focus trap 并与 Sheet 抢 Esc；
 * 而"去哪"是一维选择、选项通常 1–3 个，原生 `select` 就够。另：切换工作区**不会丢已选主体**
 * —— 主体来自 `member` prop，选择只改"去哪"，落地后由面板负责展开。</p>
 */
const router = useRouter();
type WorkspaceChoice = { id: string; name: string };
const workspaceChoices = ref<WorkspaceChoice[]>([]);
const workspaceChoiceState = ref<"idle" | "loading" | "ready" | "error">("idle");
/** **不预选**：预选第一个工作区会让一次误点直接落进别人的工作区；按钮保持禁用直到用户选。 */
const selectedWorkspaceId = ref("");

async function loadWorkspaceChoices() {
    if (props.member?.memberKind !== "agent_principal") return;
    workspaceChoiceState.value = "loading";
    workspaceChoices.value = [];
    selectedWorkspaceId.value = "";
    try {
        const workspaces = await api.listWorkspaces();
        workspaceChoices.value = workspaces.map((entry) => ({ id: entry.id, name: entry.name }));
        workspaceChoiceState.value = "ready";
    } catch (cause) {
        logger.warn("Failed to list workspaces for the agent deep link: " + String(cause));
        workspaceChoiceState.value = "error";
    }
}

function openAgentInWorkspace() {
    const target = props.member;
    if (!target || target.memberKind !== "agent_principal" || !selectedWorkspaceId.value) return;
    void router.push({
        path: `/workspace/${selectedWorkspaceId.value}`,
        query: { agent: target.memberId },
    });
    emit("update:open", false);
}

/**
 * task-1406 D2：双向之「详情 → 工作区」。
 *
 * <p>写面用现成契约 `PUT /workspaces/{ws}/agents/{pid}`：省略 `permissions` ⇒ 绑定并把上限
 * 交回基线（`capSource=baseline`），不是在这里另算一份权限。写后必须**回读**
 * `effective-cap`（D-1296 单一计算点 C1）；本页不缓存、不推断原子。</p>
 */
const bindSelected = ref<string[]>([]);
const bindBusy = ref(false);
const bindProblem = ref("");
const bindCaps = ref<Record<string, WorkspaceAgentEffectiveCap>>({});

function toggleBindChoice(workspaceId: string, checked: boolean): void {
    const next = new Set(bindSelected.value);
    if (checked) next.add(workspaceId);
    else next.delete(workspaceId);
    bindSelected.value = [...next];
}

async function refreshBoundCap(workspaceId: string, principalId: string): Promise<void> {
    const cap = await api.getWorkspaceAgentEffectiveCap(workspaceId, principalId);
    bindCaps.value = { ...bindCaps.value, [workspaceId]: cap };
}

async function bindToWorkspaces() {
    const target = props.member;
    if (!target || target.memberKind !== "agent_principal" || bindBusy.value) return;
    bindBusy.value = true;
    bindProblem.value = "";
    try {
        for (const workspaceId of bindSelected.value) {
            // 空 body = 「绑定并继承基线」，契约里已有；不新造权限口径。
            await api.updateWorkspaceAgentCap(workspaceId, target.memberId);
            await refreshBoundCap(workspaceId, target.memberId);
        }
        bindSelected.value = [];
    } catch (cause) {
        bindProblem.value =
            cause instanceof ApiError ? (cause.problem.detail ?? cause.message) : String(cause);
    } finally {
        bindBusy.value = false;
    }
}

function capSummary(cap: WorkspaceAgentEffectiveCap): string {
    return t("orgMembers.agentBindCapSummary", {
        count: cap.effectiveCap.length,
        source: cap.capSource.binding,
    });
}

watch(
    () => [props.open, props.member?.memberKind, props.member?.memberId] as const,
    ([open]) => {
        wsRows.value = [];
        wsChecked.value = 0;
        wsState.value = "idle";
        workspaceChoices.value = [];
        workspaceChoiceState.value = "idle";
        selectedWorkspaceId.value = "";
        bindSelected.value = [];
        bindCaps.value = {};
        bindProblem.value = "";
        if (!open) return;
        void loadWorkspaceChoices();
    },
    { immediate: true },
);

const kindLabel = computed(() =>
    props.member?.memberKind === "human" ? t("orgMembers.kindHuman") : t("orgMembers.kindAgent"),
);

const wsCapParams = computed(() => ({ checked: wsChecked.value, cap: WORKSPACE_PROBE_CAP }));
</script>

<template>
    <Sheet :open="open" @update:open="(value: boolean) => emit('update:open', value)">
        <SheetContent side="right" width="config" class="w-full overflow-y-auto">
            <SheetHeader>
                <SheetTitle data-testid="org-member-detail-title">
                    {{ t("orgMembers.detailTitle") }}
                </SheetTitle>
                <SheetDescription>{{ t("orgMembers.detailDesc") }}</SheetDescription>
            </SheetHeader>

            <div
                v-if="member"
                class="flex flex-col gap-5 px-4 pb-8"
                data-testid="org-member-detail"
            >
                <!--
                    身份与归属 = 同一族（task-182 J1 合并）：归属由成员视图自带的 orgUnitId 派生，
                    0 次额外请求，因此它不是独立语义组，而是身份组内的子块。
                -->
                <section data-testid="org-member-detail-identity">
                    <p class="text-base font-semibold" data-testid="org-member-detail-name">
                        {{ member.displayName ?? "—" }}
                    </p>
                    <p class="mt-1 flex items-center gap-2 text-xs text-muted-foreground">
                        <span>{{ t("orgMembers.detailKindLabel") }}</span>
                        <Badge variant="secondary" data-testid="org-member-detail-kind">
                            {{ kindLabel }}
                        </Badge>
                    </p>
                    <p class="mt-1 text-xs text-muted-foreground">
                        {{ t("orgMembers.detailIdLabel") }}:
                        <span class="font-mono" data-testid="org-member-detail-id">{{
                            member.memberId
                        }}</span>
                    </p>
                    <div class="mt-3 border-t pt-3" data-testid="org-member-detail-unit">
                        <h3 class="text-sm font-semibold">{{ t("orgMembers.detailUnitLabel") }}</h3>
                        <p class="mt-1 text-sm" data-testid="org-member-detail-unit-name">
                            {{ unitName }}
                        </p>
                        <p
                            class="mt-1 text-xs text-muted-foreground"
                            data-testid="org-member-detail-unit-cost"
                        >
                            {{ t("orgMembers.detailUnitCost") }}
                        </p>
                    </div>
                </section>

                <!--
                    智能体：三段都在工作区里 ⇒ 本页**不重复实现**，只做深链（task-44 / D-1440 A 方案）。
                    用 vendored `Select`（reka）而不是原生 select：栈内控件优先，且焦点/键盘语义
                    与全站一致，不必为"一维选择"再手搓一遍。
                -->
                <section
                    v-if="member.memberKind === 'agent_principal'"
                    class="border-t pt-4"
                    data-testid="org-member-detail-agent-open"
                >
                    <h3 class="text-sm font-semibold">{{ t("orgMembers.agentOpenTitle") }}</h3>
                    <p
                        class="mt-1 text-xs text-muted-foreground"
                        data-testid="org-member-detail-agent-open-desc"
                    >
                        {{ t("orgMembers.agentOpenDesc") }}
                    </p>
                    <p
                        v-if="workspaceChoiceState === 'loading'"
                        class="mt-2 text-sm text-muted-foreground"
                        data-testid="org-member-detail-agent-open-loading"
                    >
                        {{ t("orgMembers.agentOpenLoading") }}
                    </p>
                    <p
                        v-else-if="workspaceChoiceState === 'error'"
                        class="mt-2 text-sm text-destructive"
                        data-testid="org-member-detail-agent-open-error"
                    >
                        {{ t("orgMembers.agentOpenError") }}
                    </p>
                    <p
                        v-else-if="workspaceChoiceState === 'ready' && !workspaceChoices.length"
                        class="mt-2 text-sm text-muted-foreground"
                        data-testid="org-member-detail-agent-open-empty"
                    >
                        {{ t("orgMembers.agentOpenEmpty") }}
                    </p>
                    <template v-else-if="workspaceChoiceState === 'ready'">
                        <Select v-model="selectedWorkspaceId">
                            <SelectTrigger
                                class="mt-2 w-full"
                                data-testid="org-member-detail-agent-open-picker"
                            >
                                <SelectValue :placeholder="t('orgMembers.agentOpenPickerLabel')" />
                            </SelectTrigger>
                            <SelectContent>
                                <SelectItem
                                    v-for="choice in workspaceChoices"
                                    :key="choice.id"
                                    :value="choice.id"
                                >
                                    {{ choice.name }}
                                </SelectItem>
                            </SelectContent>
                        </Select>
                        <Button
                            variant="outline"
                            size="sm"
                            class="mt-2"
                            data-testid="org-member-detail-agent-open-button"
                            :disabled="!selectedWorkspaceId"
                            @click="openAgentInWorkspace()"
                        >
                            {{ t("orgMembers.agentOpenButton") }}
                        </Button>
                        <p
                            class="mt-2 text-xs text-muted-foreground"
                            data-testid="org-member-detail-agent-open-hint"
                        >
                            {{ t("orgMembers.agentOpenHint") }}
                        </p>
                    </template>
                    <p
                        class="mt-2 text-xs text-muted-foreground"
                        data-testid="org-member-detail-agent-open-cost"
                    >
                        {{ t("orgMembers.agentOpenCost") }}
                    </p>
                    <!--
                        task-1406 D2：单向门 → 双向。绑定在这里就能做，跳转只是「去那个工作区细看」。
                        绑定后回读 effective-cap；本页不缓存、不推断原子（D-1296 C1）。
                    -->
                    <div class="mt-4 border-t pt-3" data-testid="org-member-detail-agent-bind">
                        <h4 class="text-sm font-semibold">{{ t("orgMembers.agentBindTitle") }}</h4>
                        <p class="mt-1 text-xs text-muted-foreground">
                            {{ t("orgMembers.agentBindDesc") }}
                        </p>
                        <ul class="mt-2 max-h-40 space-y-1 overflow-y-auto">
                            <li
                                v-for="choice in workspaceChoices"
                                :key="'bind-' + choice.id"
                                class="flex items-center gap-2 text-sm"
                            >
                                <input
                                    type="checkbox"
                                    :checked="bindSelected.includes(choice.id)"
                                    :data-testid="'org-member-detail-agent-bind-pick-' + choice.id"
                                    @change="
                                        toggleBindChoice(
                                            choice.id,
                                            ($event.target as HTMLInputElement).checked,
                                        )
                                    "
                                />
                                <span class="min-w-0 truncate">{{ choice.name }}</span>
                                <span
                                    v-if="bindCaps[choice.id]"
                                    class="ms-auto font-mono text-[10px] text-muted-foreground"
                                    :data-testid="'org-member-detail-agent-bind-cap-' + choice.id"
                                >
                                    {{ capSummary(bindCaps[choice.id]) }}
                                </span>
                            </li>
                        </ul>
                        <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            class="mt-2"
                            data-testid="org-member-detail-agent-bind-submit"
                            :disabled="bindBusy || bindSelected.length === 0"
                            @click="void bindToWorkspaces()"
                        >
                            {{
                                bindBusy
                                    ? t("orgMembers.writeBusy")
                                    : t("orgMembers.agentBindSubmit")
                            }}
                        </Button>
                        <p
                            v-if="bindProblem"
                            class="mt-2 font-mono text-xs break-words text-destructive"
                            data-testid="org-member-detail-agent-bind-problem"
                        >
                            {{ bindProblem }}
                        </p>
                    </div>
                </section>

                <!-- 段①：工作区成员角色（MembersView.role，与访问角色是两条轴） -->
                <section class="border-t pt-4" data-testid="org-member-detail-workspace-role">
                    <h3 class="text-sm font-semibold">
                        {{ t("orgMembers.detailWorkspaceRoleTitle") }}
                    </h3>
                    <p class="mt-1 text-xs text-muted-foreground">
                        {{ t("orgMembers.detailWorkspaceRoleDesc") }}
                    </p>
                    <p
                        v-if="member.memberKind !== 'human'"
                        class="mt-2 text-sm text-muted-foreground"
                        data-testid="org-member-detail-workspace-role-agent"
                    >
                        {{ t("orgMembers.detailWorkspaceRoleAgent") }}
                    </p>
                    <template v-else>
                        <p
                            class="mt-1 text-xs text-muted-foreground"
                            data-testid="org-member-detail-workspace-role-cost"
                        >
                            {{ t("orgMembers.detailWorkspaceRoleCap", wsCapParams) }}
                        </p>
                        <Button
                            variant="outline"
                            size="sm"
                            class="mt-2"
                            data-testid="org-member-detail-workspace-role-load"
                            :disabled="wsState === 'loading'"
                            @click="void loadWorkspaceRoles()"
                        >
                            {{ t("orgMembers.detailWorkspaceRoleLoad") }}
                        </Button>
                        <p
                            v-if="wsState === 'loading'"
                            class="mt-2 text-sm text-muted-foreground"
                            data-testid="org-member-detail-workspace-role-loading"
                        >
                            {{ t("orgMembers.detailWorkspaceRoleLoading") }}
                        </p>
                        <p
                            v-else-if="wsState === 'error'"
                            class="mt-2 text-sm text-destructive"
                            data-testid="org-member-detail-workspace-role-error"
                        >
                            {{ t("orgMembers.detailWorkspaceRoleError") }}
                        </p>
                        <ul
                            v-else-if="wsState === 'done'"
                            class="mt-2 flex flex-col gap-1"
                            data-testid="org-member-detail-workspace-role-rows"
                        >
                            <li
                                v-for="row in wsRows"
                                :key="row.workspaceId"
                                class="flex items-center justify-between gap-2 text-sm"
                                :data-testid="'org-member-detail-workspace-role-' + row.workspaceId"
                            >
                                <span class="truncate">{{ row.workspaceName }}</span>
                                <Badge v-if="row.denied" variant="outline">
                                    {{ t("orgMembers.detailWorkspaceRoleDenied") }}
                                </Badge>
                                <span v-else-if="row.role" class="text-muted-foreground">
                                    {{ row.role }}
                                </span>
                                <span v-else class="text-muted-foreground">—</span>
                            </li>
                            <li
                                v-if="!wsRows.length"
                                class="text-sm text-muted-foreground"
                                data-testid="org-member-detail-workspace-role-empty"
                            >
                                {{ t("orgMembers.detailWorkspaceRoleEmpty") }}
                            </li>
                        </ul>
                        <p class="mt-2 text-xs text-muted-foreground">
                            {{ t("orgMembers.detailWorkspaceRoleEditHint") }}
                        </p>
                    </template>
                </section>

                <!-- 段②：访问角色绑定（实例级）—— task-1406 D3 起**可写**，实现在子组件里。 -->
                <OrgMemberAccessSection :member="member" />

                <!-- 段③：权限原子 —— task-1406 D1 接上 task-52 的他人读面（子组件）。 -->
                <OrgMemberAtomsSection :member="member" />

                <!--
                    动作：task-136 起两个入口都接真实契约（写窗口是唯一实现点）。
                    task-1407 F3：点击**不再关抽屉** —— 写窗口叠在抽屉之上，用户改完仍在原上下文里；
                    原先「先关抽屉再开弹窗」让"看着的"和"要填的"永远不在同一屏。
                    task-1407 F4：移除类是危险操作，必须有危险态（destructive + 图标），
                    且写窗口里还有一次 409/确认门，不与「改角色」同形。
                -->
                <SheetFooter class="mt-4 border-t p-0 pt-4" data-testid="org-member-detail-actions">
                    <h3 class="text-sm font-semibold">{{ t("orgMembers.detailActionsTitle") }}</h3>
                    <div class="mt-2 flex flex-wrap items-center gap-2">
                        <Button
                            v-if="
                                member?.memberKind === 'human' &&
                                member.orgUnitId &&
                                canChangeRole !== false
                            "
                            type="button"
                            variant="outline"
                            size="sm"
                            data-testid="org-member-detail-change-role"
                            :disabled="!member"
                            @click="member && emit('change-role', member)"
                        >
                            {{ t("orgMembers.detailActionChangeRole") }}
                        </Button>
                        <Button
                            v-if="member?.orgUnitId && canRemove !== false"
                            type="button"
                            variant="destructive"
                            size="sm"
                            data-testid="org-member-detail-remove"
                            :disabled="!member"
                            @click="member && emit('remove', member)"
                        >
                            <Trash2 class="mr-1 size-3" aria-hidden="true" />
                            {{ t("orgMembers.detailActionRemove") }}
                        </Button>
                    </div>
                    <p
                        v-if="blockedReason"
                        class="mt-2 text-xs text-muted-foreground"
                        data-testid="org-member-detail-blocked-reason"
                    >
                        {{ blockedReason }}
                    </p>
                    <p
                        class="mt-2 text-xs text-muted-foreground"
                        data-testid="org-member-detail-action-reason-batch"
                    >
                        {{ t("orgMembers.detailActionsBatchReason") }}
                    </p>
                    <p
                        class="mt-1 text-xs text-muted-foreground"
                        data-testid="org-member-detail-action-reason-admin"
                    >
                        {{ t("orgMembers.detailActionsAdminReason") }}
                    </p>
                </SheetFooter>
            </div>

            <p
                v-else
                class="px-4 text-sm text-muted-foreground"
                data-testid="org-member-detail-empty"
            >
                {{ t("orgMembers.selectUnit") }}
            </p>
        </SheetContent>
    </Sheet>
</template>
