import { computed, ref, watch, type Ref } from "vue";
import { useI18n } from "vue-i18n";
import {
    api,
    ApiError,
    type ApiBindingRow,
    type ApiOrgUnitMember,
    type ApiOrgUnitNode,
} from "../../../composables/api";
import {
    useTableState,
    type TableColumn,
    type TableSortDirection,
} from "../../../composables/useTableState";
import { orgUnitNames } from "./useOrgUnitTree";

export type MemberOwnership = "USER" | "INSTANCE" | null;

/** task-1450：同一张表里既有单元成员，也有「有权限看到但不在当前单元」的智能体。 */
export interface OrgMemberRow extends ApiOrgUnitMember {
    ownership: MemberOwnership;
}

export type MemberKindFilter = "all" | ApiOrgUnitMember["memberKind"];
export type MemberOwnershipFilter = "all" | "USER" | "INSTANCE" | "NONE";
export type MemberSortDir = TableSortDirection | null;

interface OrgMemberTableFilters extends Record<string, unknown> {
    search: string;
    kind: MemberKindFilter;
    unit: string;
    ownership: MemberOwnershipFilter;
    role: string;
}

export interface OrgMemberBatchOutcome {
    key: string;
    name: string;
    ok: boolean;
    detail: string;
}

export interface UseOrgMemberTableOptions {
    members: Ref<OrgMemberRow[]>;
    unit: Ref<ApiOrgUnitNode | null>;
    rolesFor: (member: OrgMemberRow) => ReadonlyArray<{ id: string; name: string }>;
    rolePresets: Ref<ReadonlyArray<{ id: string; name: string }>>;
    rolesState: Ref<"idle" | "loading" | "gated" | "error" | "ready">;
    instanceBindings: Ref<ApiBindingRow[]>;
    onReload: () => Promise<void> | void;
    onRolesReload: () => Promise<void> | void;
    /** task-1474：身份 + 权限护栏；返回空串表示可执行，否则为可读原因。 */
    guard?: (member: OrgMemberRow) => { move: string; remove: string; role: string };
    /** task-1474：自己那行不允许进入批量写集合。 */
    selectable?: (member: OrgMemberRow) => boolean;
}

export function memberRowKey(member: Pick<ApiOrgUnitMember, "memberKind" | "memberId">): string {
    return member.memberKind + ":" + member.memberId;
}

export function useOrgMemberTable(options: UseOrgMemberTableOptions) {
    const { t } = useI18n();

    const initialFilters: OrgMemberTableFilters = {
        search: "",
        kind: "all",
        unit: "all",
        ownership: "all",
        role: "all",
    };
    const kindOptions = computed(() => [
        { value: "all", label: t("orgMembers.filterAll") },
        { value: "human", label: t("orgMembers.kindHuman") },
        { value: "agent_principal", label: t("orgMembers.kindAgent") },
    ]);
    const ownershipOptions = computed(() => [
        { value: "all", label: t("orgMembers.filterAll") },
        { value: "USER", label: t("orgMembers.filterOwnershipUser") },
        { value: "INSTANCE", label: t("orgMembers.filterOwnershipInstance") },
        { value: "NONE", label: t("orgMembers.filterOwnershipNone") },
    ]);
    const unitOptions = computed(() => {
        const seen = new Map<string, string>();
        for (const member of options.members.value) {
            const id = member.orgUnitId;
            if (seen.has(id)) continue;
            seen.set(id, id ? (orgUnitNames.value.get(id) ?? id) : t("orgMembers.unitOutsideView"));
        }
        return [
            { value: "all", label: t("orgMembers.filterAll") },
            ...[...seen.entries()].map(([value, label]) => ({
                value: value || "__outside__",
                label,
            })),
        ];
    });
    const roleOptions = computed(() => [
        { value: "all", label: t("orgMembers.filterAll") },
        { value: "__none__", label: t("orgMembers.roleNone") },
        ...options.rolePresets.value.map((preset) => ({
            value: preset.id,
            label: preset.name,
        })),
    ]);
    const roleFilterDisabled = computed(() => options.rolesState.value !== "ready");
    const roleFilterReason = computed(() =>
        options.rolesState.value === "gated"
            ? t("orgMembers.roleGated")
            : options.rolesState.value === "error"
              ? t("orgMembers.roleUnread")
              : "",
    );

    function matchesUnit(member: OrgMemberRow, filter: string): boolean {
        if (filter === "all") return true;
        if (filter === "__outside__") return !member.orgUnitId;
        return member.orgUnitId === filter;
    }

    function matchesOwnership(member: OrgMemberRow, filter: MemberOwnershipFilter): boolean {
        if (filter === "all") return true;
        const value = member.ownership ?? "NONE";
        return value === filter;
    }

    function matchesRole(member: OrgMemberRow, filter: string): boolean {
        if (filter === "all") return true;
        const roleIds = options.rolesFor(member).map((role) => role.id);
        if (filter === "__none__") return roleIds.length === 0;
        return roleIds.includes(filter);
    }

    const tableColumns = computed<TableColumn<OrgMemberRow>[]>(() => [
        {
            key: "name",
            label: t("orgMembers.colName"),
            sortable: true,
            sortValue: (member) => (member.displayName ?? member.memberId).toLocaleLowerCase(),
            sortTestId: "org-member-sort-name",
            width: "26%",
            cellClass: "min-w-0 overflow-hidden",
        },
        {
            key: "kind",
            label: t("orgMembers.colKind"),
            width: "10%",
            headerClass: "whitespace-nowrap",
        },
        {
            key: "unit",
            label: t("orgMembers.colUnit"),
            width: "19%",
            cellClass: "overflow-hidden",
        },
        {
            key: "ownership",
            label: t("orgMembers.colOwnership"),
            width: "12%",
            headerClass: "whitespace-nowrap",
        },
        {
            key: "role",
            label: t("orgMembers.colRole"),
            width: "18%",
            cellClass: "overflow-hidden",
        },
        {
            key: "actions",
            label: t("orgMembers.colActions"),
            align: "end",
            width: "136px",
            cellClass: "whitespace-nowrap",
        },
    ]);

    const table = useTableState({
        rows: options.members,
        columns: tableColumns,
        rowKey: memberRowKey,
        initialFilters,
        filter: (member, filters) => {
            if (filters.kind !== "all" && member.memberKind !== filters.kind) return false;
            if (
                !matchesUnit(member, filters.unit) ||
                !matchesOwnership(member, filters.ownership) ||
                !matchesRole(member, filters.role)
            ) {
                return false;
            }
            const term = filters.search.trim().toLowerCase();
            if (!term) return true;
            return `${member.displayName ?? ""} ${member.memberId}`.toLowerCase().includes(term);
        },
        selectable: options.selectable,
    });

    const search = computed({
        get: () => table.filters.value.search,
        set: (value: string) => table.setFilter("search", value),
    });
    const kindFilter = computed({
        get: () => table.filters.value.kind,
        set: (value: MemberKindFilter) => table.setFilter("kind", value),
    });
    const unitFilter = computed({
        get: () => table.filters.value.unit,
        set: (value: string) => table.setFilter("unit", value),
    });
    const ownershipFilter = computed({
        get: () => table.filters.value.ownership,
        set: (value: MemberOwnershipFilter) => table.setFilter("ownership", value),
    });
    const roleFilter = computed({
        get: () => table.filters.value.role,
        set: (value: string) => table.setFilter("role", value),
    });

    const filteredMembers = table.rows;
    const sortDir = table.sortDirection;
    const nameSort = computed(() => table.ariaSort("name"));
    const selectedKeys = table.selectedKeys;
    const selectedRows = table.selectedRows;
    const selectedCount = table.selectedCount;
    const allSelected = table.allSelected;
    const someSelected = table.someSelected;
    const clearSelection = table.clearSelection;
    const clearFilters = table.clearFilters;
    const hasActiveFilters = table.hasActiveFilters;
    const toggleRow = table.toggleRow;
    const toggleAll = table.toggleAll;

    function toggleNameSort(): void {
        table.toggleSort("name");
    }

    watch(
        () => options.unit.value?.id,
        () => {
            table.setFilter("unit", "all");
            table.setFilter("role", "all");
            clearSelection();
        },
    );

    function problemText(cause: unknown): string {
        if (cause instanceof ApiError) {
            const detail = cause.problem.detail ?? cause.message;
            return `${cause.problem.code ? cause.problem.code + " · " : ""}${detail}`;
        }
        return String(cause);
    }

    const batchBusy = ref(false);
    const batchResults = ref<OrgMemberBatchOutcome[]>([]);

    function clearBatchResults(): void {
        batchResults.value = [];
    }

    function displayName(member: OrgMemberRow): string {
        return member.displayName ?? member.memberId;
    }

    function asBindingRow(row: {
        subjectType: string;
        subjectId: string;
        roleId: string;
    }): ApiBindingRow {
        return {
            id: "",
            subjectType: row.subjectType,
            subjectId: row.subjectId,
            roleId: row.roleId,
            roleName: "",
            grantedBy: null,
            grantedAt: null,
        };
    }

    async function finishBatch(): Promise<void> {
        if (batchResults.value.some((row) => row.ok)) {
            await options.onReload();
            await options.onRolesReload();
            clearSelection();
        }
        batchBusy.value = false;
    }

    async function moveSelected(targetUnitId: string): Promise<void> {
        if (!targetUnitId || batchBusy.value) return;
        batchBusy.value = true;
        batchResults.value = [];
        for (const member of selectedRows.value) {
            const key = memberRowKey(member);
            const blocked = options.guard?.(member).move ?? "";
            if (blocked) {
                batchResults.value.push({
                    key,
                    name: displayName(member),
                    ok: false,
                    detail: blocked,
                });
                continue;
            }
            if (member.orgUnitId === targetUnitId) {
                batchResults.value.push({
                    key,
                    name: displayName(member),
                    ok: false,
                    detail: t("orgMembers.batchAlreadyInUnit"),
                });
                continue;
            }
            try {
                await api.placeOrgUnitMember(targetUnitId, member.memberId, {
                    memberKind: member.memberKind,
                    confirmAffected: true,
                });
                batchResults.value.push({
                    key,
                    name: displayName(member),
                    ok: true,
                    detail: "",
                });
            } catch (cause) {
                batchResults.value.push({
                    key,
                    name: displayName(member),
                    ok: false,
                    detail: problemText(cause),
                });
            }
        }
        await finishBatch();
    }

    async function removeSelected(): Promise<void> {
        if (batchBusy.value) return;
        batchBusy.value = true;
        batchResults.value = [];
        for (const member of selectedRows.value) {
            const key = memberRowKey(member);
            const blocked = options.guard?.(member).remove ?? "";
            if (blocked) {
                batchResults.value.push({
                    key,
                    name: displayName(member),
                    ok: false,
                    detail: blocked,
                });
                continue;
            }
            if (!member.orgUnitId) {
                batchResults.value.push({
                    key,
                    name: displayName(member),
                    ok: false,
                    detail: t("orgMembers.batchNoUnit"),
                });
                continue;
            }
            try {
                await api.removeOrgUnitMember(member.orgUnitId, member.memberId, member.memberKind);
                batchResults.value.push({
                    key,
                    name: displayName(member),
                    ok: true,
                    detail: "",
                });
            } catch (cause) {
                batchResults.value.push({
                    key,
                    name: displayName(member),
                    ok: false,
                    detail: problemText(cause),
                });
            }
        }
        await finishBatch();
    }

    async function changeRoleSelected(roleId: string): Promise<void> {
        if (batchBusy.value) return;
        batchBusy.value = true;
        batchResults.value = [];
        let working = options.instanceBindings.value.map((row) => ({ ...row }));
        for (const member of selectedRows.value) {
            const key = memberRowKey(member);
            const blocked = options.guard?.(member).role ?? "";
            if (blocked) {
                batchResults.value.push({
                    key,
                    name: displayName(member),
                    ok: false,
                    detail: blocked,
                });
                continue;
            }
            if (member.memberKind !== "human") {
                batchResults.value.push({
                    key,
                    name: displayName(member),
                    ok: false,
                    detail: t("orgMembers.batchAgentRole"),
                });
                continue;
            }
            if (options.rolesState.value !== "ready") {
                batchResults.value.push({
                    key,
                    name: displayName(member),
                    ok: false,
                    detail: t("orgMembers.batchRoleGated"),
                });
                continue;
            }
            const subjectType =
                working.find((row) => row.subjectId === member.memberId)?.subjectType ?? "user";
            const kept = working
                .filter((row) => row.subjectId !== member.memberId)
                .map((row) => ({
                    subjectType: row.subjectType,
                    subjectId: row.subjectId,
                    roleId: row.roleId,
                }));
            const mine = roleId ? [{ subjectType, subjectId: member.memberId, roleId }] : [];
            try {
                await api.replaceBindings("instance", null, [...kept, ...mine]);
                working = [...kept, ...mine].map(asBindingRow);
                batchResults.value.push({
                    key,
                    name: displayName(member),
                    ok: true,
                    detail: "",
                });
            } catch (cause) {
                batchResults.value.push({
                    key,
                    name: displayName(member),
                    ok: false,
                    detail: problemText(cause),
                });
            }
        }
        await finishBatch();
    }

    const unitChoices = ref<Array<{ id: string; name: string; depth: number }>>([]);
    const unitChoicesState = ref<"idle" | "loading" | "ready" | "error">("idle");

    async function loadUnitChoices(force = false): Promise<void> {
        if (
            !force &&
            (unitChoicesState.value === "loading" || unitChoicesState.value === "ready")
        ) {
            return;
        }
        if (force) unitChoicesState.value = "idle";
        unitChoicesState.value = "loading";
        try {
            const choices: Array<{ id: string; name: string; depth: number }> = [];
            const queue: Array<{ id: string | null; depth: number }> = [{ id: null, depth: 0 }];
            const seen = new Set<string>();
            while (queue.length) {
                const cursor = queue.shift();
                if (!cursor) break;
                const nodes = await api.listOrgUnits(cursor.id ? { parentId: cursor.id } : {});
                for (const node of nodes) {
                    if (seen.has(node.id)) continue;
                    seen.add(node.id);
                    choices.push({ id: node.id, name: node.name, depth: cursor.depth });
                    if (node.hasChildren) queue.push({ id: node.id, depth: cursor.depth + 1 });
                }
            }
            unitChoices.value = choices;
            unitChoicesState.value = "ready";
        } catch {
            unitChoices.value = [];
            unitChoicesState.value = "error";
        }
    }

    return {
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
        hasActiveFilters,
        columns: tableColumns,
        filteredMembers,
        toggleNameSort,
        selectedKeys,
        selectedRows,
        selectedCount,
        allSelected,
        someSelected,
        clearSelection,
        toggleRow,
        toggleAll,
        setSelectedKeys: table.setSelectedKeys,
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
    };
}
