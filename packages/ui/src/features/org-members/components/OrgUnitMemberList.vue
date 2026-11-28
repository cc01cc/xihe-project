<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { Badge } from "../../../components/ui/badge";
import { Button } from "../../../components/ui/button";
import { Switch } from "../../../components/ui/switch";
import {
    api,
    ApiError,
    type ApiBindingRow,
    type ApiOrgUnitMember,
    type ApiOrgUnitNode,
    type ApiPreset,
} from "../../../composables/api";
import { listInstanceAgents } from "../../../services/instanceResources";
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

const detailMember = ref<ApiOrgUnitMember | null>(null);
const detailUnitName = ref("");
const detailOpen = ref(false);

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
    nameSort,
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
    allSelected,
    someSelected,
    toggleRow,
    toggleAll,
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

function openDetail(member: ApiOrgUnitMember) {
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
            <p class="w-full text-xs text-muted-foreground">{{ t("orgMembers.directoryHint") }}</p>
        </div>
        <div class="min-h-0 flex-1 overflow-y-auto">
            <p v-if="!unit" data-testid="org-member-hint" class="p-4 text-sm text-muted-foreground">
                {{ t("orgMembers.selectUnit") }}
            </p>
            <p
                v-else-if="loading"
                data-testid="org-member-loading"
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
                    @clear="clearFilters"
                />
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
                <table class="w-full text-sm" data-testid="org-member-table">
                    <thead>
                        <tr class="border-b text-left text-muted-foreground">
                            <th class="w-10 px-4 py-2">
                                <input
                                    type="checkbox"
                                    :checked="allSelected"
                                    :indeterminate="someSelected"
                                    :aria-label="t('orgMembers.batchSelectAll')"
                                    data-testid="org-member-select-all"
                                    @change="toggleAll(($event.target as HTMLInputElement).checked)"
                                />
                            </th>
                            <th class="px-4 py-2 font-medium" :aria-sort="nameSort">
                                <button
                                    type="button"
                                    class="inline-flex items-center gap-1 rounded-sm underline-offset-2 hover:underline focus-visible:ring-3 focus-visible:ring-ring/50"
                                    data-testid="org-member-sort-name"
                                    @click="toggleNameSort"
                                >
                                    {{ t("orgMembers.colName") }}
                                    <span aria-hidden="true">{{
                                        sortDir === "asc" ? "↑" : sortDir === "desc" ? "↓" : "↕"
                                    }}</span>
                                </button>
                            </th>
                            <th class="px-4 py-2 font-medium">{{ t("orgMembers.colKind") }}</th>
                            <th class="px-4 py-2 font-medium">{{ t("orgMembers.colUnit") }}</th>
                            <th class="px-4 py-2 font-medium">
                                {{ t("orgMembers.colOwnership") }}
                            </th>
                            <th class="px-4 py-2 font-medium">{{ t("orgMembers.colRole") }}</th>
                            <th class="px-4 py-2 text-right font-medium">
                                {{ t("orgMembers.colActions") }}
                            </th>
                        </tr>
                    </thead>
                    <tbody>
                        <tr
                            v-for="member in filteredMembers"
                            :key="member.memberKind + ':' + member.memberId"
                            class="border-b last:border-0"
                            :data-testid="'org-member-row-' + member.memberId"
                        >
                            <td class="px-4 py-2 align-top">
                                <input
                                    type="checkbox"
                                    :checked="selectedKeys.has(memberRowKey(member))"
                                    :disabled="isSelf(member)"
                                    :title="isSelf(member) ? t('orgMembers.guardSelf') : undefined"
                                    :aria-label="
                                        t('orgMembers.batchSelectOne', {
                                            name: member.displayName ?? member.memberId,
                                        })
                                    "
                                    :data-testid="'org-member-select-' + member.memberId"
                                    @change="
                                        toggleRow(
                                            member,
                                            ($event.target as HTMLInputElement).checked,
                                        )
                                    "
                                />
                            </td>
                            <td class="px-4 py-2">
                                <button
                                    type="button"
                                    class="rounded-sm text-left underline-offset-2 hover:underline focus-visible:ring-3 focus-visible:ring-ring/50"
                                    :title="member.memberId"
                                    :data-testid="'org-member-open-' + member.memberId"
                                    @click="openDetail(member)"
                                >
                                    {{ member.displayName ?? "—" }}
                                </button>
                                <Badge
                                    v-if="isSuperAdmin(member)"
                                    variant="outline"
                                    class="ms-2"
                                    :data-testid="'org-member-super-' + member.memberId"
                                >
                                    {{ t("orgMembers.superAdminBadge") }}
                                </Badge>
                            </td>
                            <td class="px-4 py-2">
                                <Badge
                                    variant="secondary"
                                    :data-testid="'org-member-kind-' + member.memberId"
                                >
                                    {{
                                        member.memberKind === "human"
                                            ? t("orgMembers.kindHuman")
                                            : t("orgMembers.kindAgent")
                                    }}
                                </Badge>
                            </td>
                            <td
                                class="px-4 py-2"
                                :data-testid="'org-member-unit-' + member.memberId"
                            >
                                {{ memberUnitLabel(member) }}
                            </td>
                            <td class="px-4 py-2">
                                <Badge variant="outline">{{ ownershipLabel(member) }}</Badge>
                            </td>
                            <td class="px-4 py-2">
                                <OrgMemberRoleCell
                                    :member="member"
                                    :roles="rolesFor(member)"
                                    :presets="rolePresetOptions"
                                    :state="rolesState"
                                    :busy="roleBusyId === member.memberId"
                                    :problem="roleProblemByMember[member.memberId]"
                                    :open="roleEditMemberId === member.memberId"
                                    :blocked-reason="roleReason(member) || undefined"
                                    @save="onRoleSave(member, $event)"
                                    @update:open="onRoleOpenChange(member, $event)"
                                />
                            </td>
                            <td class="px-4 py-2 text-right whitespace-nowrap">
                                <div class="flex flex-wrap items-center justify-end gap-1">
                                    <Button
                                        v-if="member.orgUnitId"
                                        type="button"
                                        variant="ghost"
                                        size="sm"
                                        :data-testid="'org-member-detail-' + member.memberId"
                                        @click="openDetail(member)"
                                    >
                                        {{ t("orgMembers.actionsDetail") }}
                                    </Button>
                                    <Button
                                        v-if="!moveReason(member)"
                                        type="button"
                                        variant="ghost"
                                        size="sm"
                                        :data-testid="'org-member-move-' + member.memberId"
                                        @click="beginMoveMember(member)"
                                    >
                                        {{ t("orgMembers.rowMoveAction") }}
                                    </Button>
                                    <Button
                                        v-if="!removeReason(member)"
                                        type="button"
                                        variant="ghost"
                                        size="sm"
                                        class="text-destructive"
                                        :data-testid="'org-member-remove-' + member.memberId"
                                        @click="beginRemove(member)"
                                    >
                                        {{ t("orgMembers.actionsRemove") }}
                                    </Button>
                                </div>
                                <p
                                    v-if="moveReason(member) || removeReason(member)"
                                    class="mt-1 max-w-48 text-[11px] whitespace-normal text-muted-foreground"
                                    :data-testid="'org-member-guard-' + member.memberId"
                                >
                                    {{ removeReason(member) || moveReason(member) }}
                                </p>
                            </td>
                        </tr>
                        <tr v-if="!filteredMembers.length" data-testid="org-member-empty">
                            <td colspan="7" class="px-4 py-6 text-sm text-muted-foreground">
                                {{
                                    members.length
                                        ? t("orgMembers.filterNoMatch")
                                        : t("orgMembers.membersEmpty")
                                }}
                            </td>
                        </tr>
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
                    </tbody>
                    <tfoot v-if="unit">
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
                                    <p class="text-xs text-muted-foreground">
                                        {{ t("orgMembers.addInlineHint") }}
                                    </p>
                                </div>
                            </td>
                        </tr>
                    </tfoot>
                </table>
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
