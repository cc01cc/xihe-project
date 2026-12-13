import { computed, ref, watch, type Ref } from "vue";
import { useQuery, useQueryClient } from "@tanstack/vue-query";
import { useT } from "@/i18n/useT";
import {
    api,
    ApiError,
    type ApiOrgUnitMember,
    type ApiOrgUnitNode,
} from "../../../composables/api";
import {
    useTableState,
    type TableColumn,
    type TableSortDirection,
} from "../../../composables/useTableState";
import { orgUnitNames } from "./useOrgUnitTree";
import { fetchOrgUnitChoices, orgUnitQueryKeys, type OrgUnitChoice } from "../orgMemberQueries";

export type OrgMemberRow = ApiOrgUnitMember;

export type MemberKindFilter = "all" | ApiOrgUnitMember["memberKind"];
export type MemberSortDir = TableSortDirection | null;

interface OrgMemberTableFilters extends Record<string, unknown> {
    search: string;
    kind: MemberKindFilter;
    unit: string;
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
    onReload: () => Promise<void> | void;
    /** 身份 + 权限护栏；返回空串表示可执行，否则为可读原因。 */
    guard?: (member: OrgMemberRow) => { move: string; remove: string };
    /** 自己那行不允许进入批量写集合。 */
    selectable?: (member: OrgMemberRow) => boolean;
}

export function memberRowKey(member: Pick<ApiOrgUnitMember, "memberKind" | "memberId">): string {
    return member.memberKind + ":" + member.memberId;
}

export function useOrgMemberTable(options: UseOrgMemberTableOptions) {
    const t = useT();
    const queryClient = useQueryClient();

    const initialFilters: OrgMemberTableFilters = {
        search: "",
        kind: "all",
        unit: "all",
    };
    const kindOptions = computed(() => [
        { value: "all", label: t("orgMembers.filterAll") },
        { value: "human", label: t("orgMembers.kindHuman") },
        { value: "agent_principal", label: t("orgMembers.kindAgent") },
    ]);
    const unitOptions = computed(() => {
        const seen = new Map<string, string>();
        for (const member of options.members.value) {
            const id = member.orgUnitId;
            if (seen.has(id)) continue;
            seen.set(id, orgUnitNames.value.get(id) ?? id);
        }
        return [
            { value: "all", label: t("orgMembers.filterAll") },
            ...[...seen.entries()].map(([value, label]) => ({
                value,
                label,
            })),
        ];
    });
    function matchesUnit(member: OrgMemberRow, filter: string): boolean {
        if (filter === "all") return true;
        return member.orgUnitId === filter;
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
            width: "22%",
            cellClass: "overflow-hidden",
        },
        {
            key: "workspaceScope",
            label: t("orgMembers.colWorkspaceScope"),
            width: "20%",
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
            if (!matchesUnit(member, filters.unit)) return false;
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

    async function finishBatch(): Promise<void> {
        if (batchResults.value.some((row) => row.ok)) {
            await options.onReload();
            clearSelection();
            // 写成功后显式失效组织单元读面：下一次打开移动/批量面板拿到的是新结构，
            // 而不是靠「每次都传 force=true」绕开缓存。
            void queryClient.invalidateQueries({ queryKey: orgUnitQueryKeys.all });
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

    // 组织单元清单是「结构性字典」：一次会话内几乎不变，写单元后才会变。
    // 所以缓存与失效交给 Vue Query，界面按需触发（面板打开时才走一次 N+1 树）。
    const requestedUnitChoices = ref(false);
    const unitChoicesQuery = useQuery({
        queryKey: orgUnitQueryKeys.choices(),
        queryFn: fetchOrgUnitChoices,
        enabled: requestedUnitChoices,
    });
    const unitChoices = computed<OrgUnitChoice[]>(() => unitChoicesQuery.data.value ?? []);
    const unitChoicesState = computed<"idle" | "loading" | "ready" | "error">(() => {
        if (unitChoicesQuery.isFetching.value) return "loading";
        if (unitChoicesQuery.isError.value) return "error";
        return unitChoicesQuery.data.value ? "ready" : "idle";
    });

    /**
     * 面板打开时调用。
     *
     * 命中**未过期**的缓存就直接用清单；被写路径失效过（stale）或显式 force 才重走树。
     * 只看「有没有 data」是不够的：失效后 data 仍在，只是标了 stale，那样会拿旧结构上屏。
     */
    async function loadUnitChoices(force = false): Promise<void> {
        const stale = unitChoicesQuery.isStale.value;
        if (!force && unitChoicesQuery.data.value && !stale) return;
        requestedUnitChoices.value = true;
        if (force || stale) await unitChoicesQuery.refetch();
    }

    return {
        search,
        kindFilter,
        unitFilter,
        sortDir,
        nameSort,
        kindOptions,
        unitOptions,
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
        unitChoices,
        unitChoicesState,
        loadUnitChoices,
    };
}
