<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { MoreHorizontal, Plus } from "@lucide/vue";
import { Badge } from "../../../components/ui/badge";
import { Button } from "../../../components/ui/button";
import {
    DropdownMenu,
    DropdownMenuContent,
    DropdownMenuItem,
    DropdownMenuTrigger,
} from "../../../components/ui/dropdown-menu";
import { Switch } from "../../../components/ui/switch";
import { DataTable } from "../../../components/ui/table";
import {
    api,
    ApiError,
    type ApiBindingRow,
    type ApiOrgUnitMember,
    type ApiOrgUnitNode,
    type ApiPreset,
} from "../../../composables/api";
import { listInstanceAgents } from "../../../services/instanceResources";
import { useInstanceWriteGate } from "../../../composables/useInstanceWriteGate";
import InstanceAgentCreateDialog from "../../../components/settings/instance-agents/InstanceAgentCreateDialog.vue";
import {
    classifyOrgTreeError,
    orgUnitNames,
    resolveOrgUnitNames,
    type OrgTreeErrorKind,
} from "../composables/useOrgUnitTree";
import {
    memberRowKey,
    useOrgMemberTable,
    type MemberOwnership,
    type OrgMemberRow,
} from "../composables/useOrgMemberTable";
import { useOrgMemberGuards } from "../composables/useOrgMemberGuards";
import { useAuthStore } from "../../../stores/auth";
import OrgMemberBatchBar from "./OrgMemberBatchBar.vue";
import OrgMemberDetailSheet from "./OrgMemberDetailSheet.vue";
import OrgMemberFilterBar from "./OrgMemberFilterBar.vue";
import OrgMemberMoveDialog from "./OrgMemberMoveDialog.vue";
import OrgMemberReasonHint from "./OrgMemberReasonHint.vue";
import OrgMemberRemoveDialog from "./OrgMemberRemoveDialog.vue";
import OrgMemberRoleCell from "./OrgMemberRoleCell.vue";
import OrgUnitMemberAttachRow from "./OrgUnitMemberAttachRow.vue";
import OrgUnitMemberCreateRow from "./OrgUnitMemberCreateRow.vue";

const props = defineProps<{
    unit: ApiOrgUnitNode | null;
    /** 写操作成功后的重取令牌（J5）。 */
    refreshToken?: number;
}>();
const { t } = useI18n();
const auth = useAuthStore();

const members = ref<OrgMemberRow[]>([]),
    loading = ref(false),
    error = ref<OrgTreeErrorKind | "">(""),
    errorDetail = ref(""),
    includeDescendants = ref(true),
    directoryError = ref("");

let loadSeq = 0;
const loadedUnitId = ref<string | null>(null);

async function load() {
    if (!props.unit) return;
    const unit = props.unit;
    if (loadedUnitId.value !== unit.id) {
        loadedUnitId.value = unit.id;
        members.value = [];
    }
    const seq = ++loadSeq;
    // 写后刷新同单元时不要切回整表 loading：新建成员行内的一次性密码必须在刷新后仍可见。
    loading.value = members.value.length === 0;
    error.value = "";
    errorDetail.value = "";
    directoryError.value = "";
    try {
        const [unitResult, mineResult, instanceResult] = await Promise.allSettled([
            api.listOrgUnitMembers(unit.id, {
                includeDescendants: includeDescendants.value,
            }),
            api.listMyAgentPrincipals(),
            listInstanceAgents(),
        ]);
        if (unitResult.status === "rejected") throw unitResult.reason;
        const rows = unitResult.value;
        await resolveOrgUnitNames(
            unit,
            rows.map((row) => row.orgUnitId),
        );
        if (seq !== loadSeq) return;
        const directory = new Map<string, { name: string; ownership: MemberOwnership }>();
        if (mineResult.status === "fulfilled") {
            for (const principal of mineResult.value) {
                directory.set(principal.principalId, {
                    name: principal.name,
                    ownership: principal.ownership ?? "USER",
                });
            }
        }
        if (instanceResult.status === "fulfilled") {
            for (const agent of instanceResult.value.agents) {
                directory.set(agent.id, { name: agent.name, ownership: "INSTANCE" });
            }
        }
        const directoryProblems: string[] = [];
        if (mineResult.status === "rejected")
            directoryProblems.push(problemText(mineResult.reason));
        if (instanceResult.status === "rejected") {
            directoryProblems.push(problemText(instanceResult.reason));
        }
        directoryError.value = directoryProblems.join(" · ");
        const merged: OrgMemberRow[] = rows.map((row) => ({
            memberKind: row.memberKind,
            memberId: row.memberId,
            orgUnitId: row.orgUnitId,
            displayName: row.displayName,
            ownership:
                row.memberKind === "human"
                    ? "USER"
                    : (directory.get(row.memberId)?.ownership ?? null),
        }));
        const seen = new Set(merged.map((row) => row.memberKind + ":" + row.memberId));
        for (const [memberId, info] of directory) {
            if (seen.has("agent_principal:" + memberId)) continue;
            merged.push({
                memberKind: "agent_principal",
                memberId,
                orgUnitId: "",
                displayName: info.name,
                ownership: info.ownership,
            });
        }
        members.value = merged;
    } catch (cause) {
        if (seq !== loadSeq) return;
        error.value = classifyOrgTreeError(cause);
        errorDetail.value =
            cause instanceof ApiError ? (cause.problem.detail ?? cause.message) : String(cause);
        members.value = [];
    } finally {
        if (seq === loadSeq) loading.value = false;
    }
}

watch(
    () => [props.unit?.id, includeDescendants.value],
    () => void load(),
    { immediate: true },
);

watch(
    () => props.refreshToken,
    () => void load(),
);

function unitDisplayName(id: string): string {
    return orgUnitNames.value.get(id) ?? "—";
}

function memberUnitLabel(member: ApiOrgUnitMember): string {
    return member.orgUnitId ? unitDisplayName(member.orgUnitId) : t("orgMembers.unitOutsideView");
}

function ownershipLabel(member: OrgMemberRow): string {
    if (member.memberKind === "human") return t("orgMembers.ownershipUser");
    if (member.ownership === "INSTANCE") return t("orgMembers.ownershipInstance");
    if (member.ownership === "USER") return t("orgMembers.ownershipUserAgent");
    return "—";
}

/** task-1496：详情要区分实例主体与用户主体 ⇒ 保住列表行的 `ownership`，不在抽屉里重查。 */
const detailMember = ref<OrgMemberRow | null>(null);
const detailUnitName = ref("");
const detailOpen = ref(false);

/**
 * task-1508：实例层「新建」入口。1471 删掉设置页后，带模型意图的创建只剩这个挂载点。
 *
 * <p>权限与详情区同源（`MANAGE_AGENT_PRINCIPALS` 三态门）；创建后按 **id 差集**定位新主体
 * —— 对话框只回 `created` 不带 id，差集是唯一不依赖名字的定位方式。</p>
 */
const INSTANCE_AGENT_ATOM = "MANAGE_AGENT_PRINCIPALS";
const { canWrite: canManageInstanceAgent, state: instanceGateState } =
    useInstanceWriteGate(INSTANCE_AGENT_ATOM);
const instanceCreateOpen = ref(false);
const instanceIdsBeforeCreate = ref<string[]>([]);

const instanceCreateTitle = computed(() => {
    if (instanceGateState.value === "allowed") return t("orgMembers.createInstanceAgentHint");
    if (instanceGateState.value === "loading") return t("orgMembers.agentWriteGateLoading");
    if (instanceGateState.value === "error") return t("orgMembers.agentWriteGateError");
    return t("orgMembers.agentWriteAtomMissing");
});

function openInstanceCreate(): void {
    instanceIdsBeforeCreate.value = members.value
        .filter((row) => row.ownership === "INSTANCE")
        .map((row) => row.memberId);
    instanceCreateOpen.value = true;
}

async function onInstanceAgentCreated(): Promise<void> {
    const before = new Set(instanceIdsBeforeCreate.value);
    await load();
    const created = members.value.find(
        (row) => row.ownership === "INSTANCE" && !before.has(row.memberId),
    );
    if (created) openDetail(created);
}

const createOpen = ref(false);
const attachOpen = ref(false);
const removingMember = ref<ApiOrgUnitMember | null>(null);
const removeBusy = ref(false);
const removeProblem = ref("");
const movingMember = ref<ApiOrgUnitMember | null>(null);
const movingBusy = ref(false);
const movingProblem = ref("");

const instanceBindings = ref<ApiBindingRow[]>([]);
const presets = ref<ApiPreset[]>([]);
const rolesState = ref<"idle" | "loading" | "gated" | "error" | "ready">("idle");
const roleEditMemberId = ref<string | null>(null);
const roleBusyId = ref<string | null>(null);
const roleProblemByMember = ref<Record<string, string>>({});

const rolePresetOptions = computed(() =>
    presets.value.map((preset) => ({
        id: preset.id,
        name: preset.displayName || preset.name,
    })),
);

function problemText(cause: unknown): string {
    if (cause instanceof ApiError) {
        const detail = cause.problem.detail ?? cause.message;
        return `${cause.problem.code ? cause.problem.code + " · " : ""}${detail}`;
    }
    return String(cause);
}

async function loadRoles(): Promise<void> {
    if (!props.unit) {
        rolesState.value = "idle";
        return;
    }
    rolesState.value = "loading";
    try {
        await auth.ensureSelfPermissions();
        if (!auth.canManageRoles) {
            instanceBindings.value = [];
            presets.value = [];
            rolesState.value = "gated";
            return;
        }
        const [set, catalog] = await Promise.all([api.getBindings("instance"), api.listPresets()]);
        instanceBindings.value = set.bindings;
        presets.value = catalog;
        rolesState.value = "ready";
    } catch {
        instanceBindings.value = [];
        presets.value = [];
        rolesState.value = "error";
    }
}

watch(
    () => [props.unit?.id, props.refreshToken],
    () => void loadRoles(),
    { immediate: true },
);

watch(
    () => props.unit?.id,
    () => {
        createOpen.value = false;
        attachOpen.value = false;
        removingMember.value = null;
        roleEditMemberId.value = null;
        detailOpen.value = false;
    },
);

watch(detailOpen, (open) => {
    if (!open) void loadRoles();
});

function rolesFor(member: ApiOrgUnitMember): Array<{ id: string; name: string }> {
    return instanceBindings.value
        .filter((row) => row.subjectId === member.memberId)
        .map((row) => ({
            id: row.roleId,
            name:
                row.roleName ||
                presets.value.find((preset) => preset.id === row.roleId)?.displayName ||
                row.roleId,
        }));
}

const {
    isSelf,
    isSuperAdmin,
    moveReason,
    removeReason,
    roleReason,
    detailBlockedReason,
    batchMoveBlockedReason,
    batchRoleBlockedReason,
} = useOrgMemberGuards({ auth, rolesState, instanceBindings });

const {
    search,
    kindFilter,
    unitFilter,
    ownershipFilter,
    roleFilter,
    sortDir,
    columns,
    kindOptions,
    ownershipOptions,
    unitOptions,
    roleOptions,
    roleFilterDisabled,
    roleFilterReason,
    filteredMembers,
    toggleNameSort,
    selectedKeys,
    selectedCount,
    setSelectedKeys,
    hasActiveFilters,
    clearFilters,
    batchBusy,
    batchResults,
    clearBatchResults,
    moveSelected,
    removeSelected,
    changeRoleSelected,
    unitChoices,
    unitChoicesState,
    loadUnitChoices,
} = useOrgMemberTable({
    members,
    unit: computed(() => props.unit),
    rolesFor,
    rolePresets: rolePresetOptions,
    rolesState,
    instanceBindings,
    onReload: load,
    onRolesReload: loadRoles,
    guard: (member) => ({
        move: moveReason(member),
        remove: removeReason(member),
        role: roleReason(member),
    }),
    selectable: (member) => !isSelf(member),
});

function memberSelectable(member: OrgMemberRow): boolean {
    return !isSelf(member);
}

function memberRowAttrs(member: OrgMemberRow): Record<string, string> {
    return { "data-testid": `org-member-row-${member.memberId}` };
}

function memberSelectLabel(member: OrgMemberRow): string {
    return t("orgMembers.batchSelectOne", {
        name: member.displayName ?? member.memberId,
    });
}

function memberSelectTestId(member: OrgMemberRow): string {
    return `org-member-select-${member.memberId}`;
}

function memberSelectDisabledTitle(member: OrgMemberRow): string | undefined {
    return isSelf(member) ? t("orgMembers.guardSelf") : undefined;
}

function actionBlockedReason(member: OrgMemberRow): string {
    return [...new Set([moveReason(member), removeReason(member)].filter(Boolean))].join(" · ");
}

function beginMoveMember(member: ApiOrgUnitMember): void {
    if (moveReason(member)) return;
    movingProblem.value = "";
    movingMember.value = member;
}

async function confirmMoveMember(unitId: string): Promise<void> {
    const member = movingMember.value;
    if (!member || movingBusy.value) return;
    movingBusy.value = true;
    movingProblem.value = "";
    try {
        await api.placeOrgUnitMember(unitId, member.memberId, {
            memberKind: member.memberKind,
            confirmAffected: true,
        });
        movingMember.value = null;
        await load();
        await loadRoles();
    } catch (cause) {
        movingProblem.value = problemText(cause);
    } finally {
        movingBusy.value = false;
    }
}

function onRoleOpenChange(member: ApiOrgUnitMember, value: boolean): void {
    if (value) roleEditMemberId.value = member.memberId;
    else if (roleEditMemberId.value === member.memberId) roleEditMemberId.value = null;
}

async function onRoleSave(member: ApiOrgUnitMember, roleIds: string[]): Promise<void> {
    if (!auth.canManageRoles) return;
    roleBusyId.value = member.memberId;
    const nextProblems = { ...roleProblemByMember.value };
    delete nextProblems[member.memberId];
    roleProblemByMember.value = nextProblems;
    try {
        const subjectType =
            instanceBindings.value.find((row) => row.subjectId === member.memberId)?.subjectType ??
            (member.memberKind === "human" ? "user" : "agent_principal");
        const kept = instanceBindings.value
            .filter((row) => row.subjectId !== member.memberId)
            .map((row) => ({
                subjectType: row.subjectType,
                subjectId: row.subjectId,
                roleId: row.roleId,
            }));
        const mine = roleIds.map((roleId) => ({
            subjectType,
            subjectId: member.memberId,
            roleId,
        }));
        await api.replaceBindings("instance", null, [...kept, ...mine]);
        await loadRoles();
        roleEditMemberId.value = null;
    } catch (cause) {
        roleProblemByMember.value = {
            ...roleProblemByMember.value,
            [member.memberId]: problemText(cause),
        };
    } finally {
        roleBusyId.value = null;
    }
}

function onMemberCreated(): void {
    void load();
    void loadRoles();
}

function onMemberAttached(): void {
    void load();
    void loadRoles();
}

function beginRemove(member: ApiOrgUnitMember): void {
    if (!member.orgUnitId) return;
    removeProblem.value = "";
    removingMember.value = member;
}

async function confirmRemove(): Promise<void> {
    const member = removingMember.value;
    if (!member || !member.orgUnitId) return;
    removeBusy.value = true;
    removeProblem.value = "";
    try {
        await api.removeOrgUnitMember(member.orgUnitId, member.memberId, member.memberKind);
        removingMember.value = null;
        await load();
        await loadRoles();
    } catch (cause) {
        removeProblem.value = problemText(cause);
    } finally {
        removeBusy.value = false;
    }
}

function openDetail(member: OrgMemberRow) {
    detailMember.value = member;
    detailUnitName.value = memberUnitLabel(member);
    detailOpen.value = true;
}

function onDetailChangeRole(member: ApiOrgUnitMember): void {
    if (member.memberKind !== "human") return;
    detailOpen.value = false;
    roleEditMemberId.value = member.memberId;
}

function onDetailRemove(member: ApiOrgUnitMember): void {
    detailOpen.value = false;
    if (!member.orgUnitId) return;
    beginRemove(member);
}

/** task-1496：实例主体退役成功后关闭抽屉并重拉列表 —— 主体不该继续出现在成员表里。 */
function onDetailRetired(): void {
    detailOpen.value = false;
    void load();
}

const errorTitle = computed(() =>
    error.value === "not-found"
        ? t("orgMembers.notFoundTitle")
        : error.value === "forbidden"
          ? t("orgMembers.atomDeniedTitle")
          : t("orgMembers.membersError"),
);
const errorDesc = computed(() =>
    error.value === "not-found"
        ? t("orgMembers.notFoundDesc")
        : error.value === "forbidden"
          ? t("orgMembers.atomDeniedDesc")
          : errorDetail.value,
);
</script>

<template>
    <div class="flex h-full min-h-0 flex-col" data-testid="org-member-list">
        <div class="flex flex-wrap items-center gap-3 border-b px-4 py-3">
            <div class="min-w-0">
                <p class="truncate text-sm font-semibold" data-testid="org-member-scope">
                    {{
                        unit
                            ? t("orgMembers.currentUnit", { name: unit.name })
                            : t("orgMembers.membersTitle")
                    }}
                </p>
            </div>
            <label
                class="ms-auto flex items-center gap-2 text-sm text-muted-foreground"
                :title="t('orgMembers.includeDescendantsTitle')"
            >
                {{ t("orgMembers.includeDescendants") }}
                <Switch
                    :model-value="includeDescendants"
                    data-testid="org-member-descendants"
                    @update:model-value="includeDescendants = $event"
                />
            </label>
        </div>
        <div class="min-h-0 flex-1 overflow-y-auto">
            <p v-if="!unit" data-testid="org-member-hint" class="p-4 text-sm text-muted-foreground">
                {{ t("orgMembers.selectUnit") }}
            </p>
            <p
                v-else-if="loading"
                data-testid="org-member-loading"
                role="status"
                class="p-4 text-sm text-muted-foreground"
            >
                {{ t("orgMembers.membersLoading") }}
            </p>
            <div v-else-if="error" data-testid="org-member-error" class="p-4">
                <p class="text-sm font-medium">{{ errorTitle }}</p>
                <p class="mt-1 text-sm text-muted-foreground">{{ errorDesc }}</p>
                <button
                    v-if="error === 'other'"
                    type="button"
                    data-testid="org-member-retry"
                    class="mt-2 rounded-md border px-2 py-1 text-sm hover:bg-accent"
                    @click="void load()"
                >
                    {{ t("orgMembers.retry") }}
                </button>
            </div>
            <template v-else>
                <p
                    v-if="directoryError"
                    data-testid="org-member-directory-warning"
                    class="border-b px-4 py-2 text-xs text-destructive"
                >
                    {{ t("orgMembers.directoryPartial", { detail: directoryError }) }}
                </p>
                <DataTable
                    :rows="filteredMembers"
                    :columns="columns"
                    :row-key="memberRowKey"
                    :row-attrs="memberRowAttrs"
                    :selectable="memberSelectable"
                    :selected-keys="selectedKeys"
                    :select-all-label="t('orgMembers.batchSelectAll')"
                    select-all-test-id="org-member-select-all"
                    :row-select-label="memberSelectLabel"
                    :row-select-test-id="memberSelectTestId"
                    :row-select-disabled="isSelf"
                    :row-select-disabled-title="memberSelectDisabledTitle"
                    sort-key="name"
                    :sort-direction="sortDir"
                    wrapper-class="min-h-0"
                    head-class="border-b bg-card text-left text-muted-foreground"
                    header-cell-class="px-3 py-2"
                    body-cell-class="px-3 py-2 align-middle"
                    table-class="w-full table-fixed text-sm"
                    :table-label="t('orgMembers.membersTitle')"
                    table-test-id="org-member-table"
                    empty-mode="row"
                    empty-test-id="org-member-empty"
                    :filters-active="hasActiveFilters"
                    :clear-filters-label="t('orgMembers.filterClear')"
                    clear-filters-test-id="org-member-filter-clear"
                    clear-filters-class="mb-3 me-4"
                    filter-bar-class="border-b"
                    @sort="toggleNameSort"
                    @update:selected-keys="setSelectedKeys"
                    @clear-filters="clearFilters"
                >
                    <template #filters>
                        <OrgMemberFilterBar
                            :search="search"
                            :kind="kindFilter"
                            :unit="unitFilter"
                            :ownership="ownershipFilter"
                            :role="roleFilter"
                            :kind-options="kindOptions"
                            :unit-options="unitOptions"
                            :ownership-options="ownershipOptions"
                            :role-options="roleOptions"
                            :role-disabled="roleFilterDisabled"
                            :role-reason="roleFilterReason"
                            @update:search="search = $event"
                            @update:kind="kindFilter = $event"
                            @update:unit="unitFilter = $event"
                            @update:ownership="ownershipFilter = $event"
                            @update:role="roleFilter = $event"
                        />
                    </template>
                    <template #toolbar>
                        <OrgMemberBatchBar
                            :selected-count="selectedCount"
                            :busy="batchBusy"
                            :results="batchResults"
                            :unit-choices="unitChoices"
                            :unit-choices-state="unitChoicesState"
                            :role-options="rolePresetOptions"
                            :move-blocked-reason="batchMoveBlockedReason"
                            :remove-blocked-reason="batchMoveBlockedReason"
                            :role-blocked-reason="batchRoleBlockedReason"
                            @move="moveSelected"
                            @remove="removeSelected"
                            @change-role="changeRoleSelected"
                            @load-units="loadUnitChoices(true)"
                            @clear-results="clearBatchResults"
                        />
                    </template>
                    <template #cell-name="{ row }">
                        <div class="flex min-w-0 items-center gap-2">
                            <button
                                type="button"
                                class="min-w-0 truncate rounded-sm text-left underline-offset-2 hover:underline focus-visible:ring-3 focus-visible:ring-ring/50"
                                :title="row.memberId"
                                :data-testid="'org-member-open-' + row.memberId"
                                @click="openDetail(row)"
                            >
                                {{ row.displayName ?? "—" }}
                            </button>
                            <Badge
                                v-if="isSuperAdmin(row)"
                                variant="outline"
                                class="shrink-0"
                                :data-testid="'org-member-super-' + row.memberId"
                            >
                                {{ t("orgMembers.superAdminBadge") }}
                            </Badge>
                        </div>
                    </template>
                    <template #cell-kind="{ row }">
                        <Badge variant="secondary" :data-testid="'org-member-kind-' + row.memberId">
                            {{
                                row.memberKind === "human"
                                    ? t("orgMembers.kindHuman")
                                    : t("orgMembers.kindAgent")
                            }}
                        </Badge>
                    </template>
                    <template #cell-unit="{ row }">
                        <span
                            class="block truncate"
                            :title="memberUnitLabel(row)"
                            :data-testid="'org-member-unit-' + row.memberId"
                        >
                            {{ memberUnitLabel(row) }}
                        </span>
                    </template>
                    <template #cell-ownership="{ row }">
                        <Badge variant="outline">{{ ownershipLabel(row) }}</Badge>
                    </template>
                    <template #cell-role="{ row }">
                        <OrgMemberRoleCell
                            :member="row"
                            :roles="rolesFor(row)"
                            :presets="rolePresetOptions"
                            :state="rolesState"
                            :busy="roleBusyId === row.memberId"
                            :problem="roleProblemByMember[row.memberId]"
                            :open="roleEditMemberId === row.memberId"
                            :blocked-reason="roleReason(row) || undefined"
                            @save="onRoleSave(row, $event)"
                            @update:open="onRoleOpenChange(row, $event)"
                        />
                    </template>
                    <template #cell-actions="{ row }">
                        <div class="flex items-center justify-end gap-1 whitespace-nowrap">
                            <Button
                                type="button"
                                variant="ghost"
                                size="sm"
                                :data-testid="'org-member-detail-' + row.memberId"
                                @click="openDetail(row)"
                            >
                                {{ t("orgMembers.actionsDetail") }}
                            </Button>
                            <OrgMemberReasonHint
                                v-if="actionBlockedReason(row)"
                                :reason="actionBlockedReason(row)"
                                :testid="'org-member-action-reason-' + row.memberId"
                            />
                            <DropdownMenu v-if="row.orgUnitId">
                                <DropdownMenuTrigger as-child>
                                    <Button
                                        type="button"
                                        variant="ghost"
                                        size="icon-sm"
                                        :aria-label="
                                            t('orgMembers.actionsMoreFor', {
                                                name: row.displayName ?? row.memberId,
                                            })
                                        "
                                        :data-testid="'org-member-actions-' + row.memberId"
                                    >
                                        <MoreHorizontal class="size-4" aria-hidden="true" />
                                    </Button>
                                </DropdownMenuTrigger>
                                <DropdownMenuContent class="w-56 p-1.5">
                                    <DropdownMenuItem
                                        :disabled="!!moveReason(row)"
                                        :data-testid="'org-member-move-' + row.memberId"
                                        @select="beginMoveMember(row)"
                                    >
                                        {{ t("orgMembers.rowMoveAction") }}
                                    </DropdownMenuItem>
                                    <DropdownMenuItem
                                        variant="destructive"
                                        :disabled="!!removeReason(row)"
                                        :data-testid="'org-member-remove-' + row.memberId"
                                        @select="beginRemove(row)"
                                    >
                                        {{ t("orgMembers.actionsRemove") }}
                                    </DropdownMenuItem>
                                </DropdownMenuContent>
                            </DropdownMenu>
                        </div>
                    </template>
                    <template #empty>
                        {{
                            members.length
                                ? t("orgMembers.filterNoMatch")
                                : t("orgMembers.membersEmpty")
                        }}
                    </template>
                    <template #body-extra>
                        <OrgUnitMemberCreateRow
                            v-if="unit && createOpen"
                            :unit="unit"
                            :refresh="onMemberCreated"
                            @close="createOpen = false"
                            @cancel="createOpen = false"
                        />
                        <OrgUnitMemberAttachRow
                            v-if="unit && attachOpen"
                            :unit="unit"
                            @attached="onMemberAttached"
                            @close="attachOpen = false"
                            @cancel="attachOpen = false"
                        />
                    </template>
                    <template v-if="unit" #footer>
                        <tr class="border-t">
                            <td colspan="7" class="px-4 py-2">
                                <div class="flex flex-wrap items-center gap-2">
                                    <Button
                                        v-if="!createOpen"
                                        type="button"
                                        variant="outline"
                                        size="sm"
                                        data-testid="org-member-add-new"
                                        @click="
                                            attachOpen = false;
                                            createOpen = true;
                                        "
                                    >
                                        {{ t("orgMembers.inlineCreate") }}
                                    </Button>
                                    <Button
                                        v-if="!attachOpen"
                                        type="button"
                                        variant="outline"
                                        size="sm"
                                        data-testid="org-member-add-existing"
                                        @click="
                                            createOpen = false;
                                            attachOpen = true;
                                        "
                                    >
                                        {{ t("orgMembers.inlineAttach") }}
                                    </Button>
                                    <Button
                                        type="button"
                                        variant="outline"
                                        size="sm"
                                        data-testid="org-member-add-instance-agent"
                                        :disabled="!canManageInstanceAgent"
                                        :title="instanceCreateTitle"
                                        @click="openInstanceCreate"
                                    >
                                        <Plus class="size-4" aria-hidden="true" />
                                        {{ t("orgMembers.createInstanceAgent") }}
                                    </Button>
                                    <p class="text-xs text-muted-foreground">
                                        {{ t("orgMembers.addInlineHint") }}
                                    </p>
                                </div>
                            </td>
                        </tr>
                    </template>
                </DataTable>
            </template>
        </div>
        <OrgMemberDetailSheet
            :member="detailMember"
            :open="detailOpen"
            :unit-name="detailUnitName"
            :can-change-role="detailMember ? !roleReason(detailMember) : true"
            :can-remove="detailMember ? !removeReason(detailMember) : true"
            :blocked-reason="detailMember ? detailBlockedReason(detailMember) : ''"
            @update:open="detailOpen = $event"
            @change-role="onDetailChangeRole"
            @remove="onDetailRemove"
            @retired="onDetailRetired"
        />
        <InstanceAgentCreateDialog
            v-model:open="instanceCreateOpen"
            @created="onInstanceAgentCreated"
        />
        <OrgMemberMoveDialog
            :open="movingMember !== null"
            :member-name="movingMember?.displayName ?? movingMember?.memberId ?? ''"
            :unit-choices="unitChoices"
            :unit-choices-state="unitChoicesState"
            :busy="movingBusy"
            :problem="movingProblem"
            @update:open="
                (value) => {
                    if (!value) movingMember = null;
                }
            "
            @confirm="confirmMoveMember"
            @load-units="loadUnitChoices(true)"
        />
        <OrgMemberRemoveDialog
            :open="removingMember !== null"
            :member-name="removingMember?.displayName ?? t('orgMembers.actionsRemove')"
            :self-warning="!!removingMember && auth.user?.id === removingMember.memberId"
            :busy="removeBusy"
            :problem="removeProblem"
            @update:open="
                (value) => {
                    if (!value) removingMember = null;
                }
            "
            @confirm="void confirmRemove()"
        />
    </div>
</template>
