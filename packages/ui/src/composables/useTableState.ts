import { computed, ref, toValue, watch, type MaybeRefOrGetter } from "vue";

export type TableSortDirection = "asc" | "desc";

export interface TableSortState {
    key: string;
    direction: TableSortDirection;
}

export interface TableColumn<T> {
    key: string;
    label?: string;
    sortable?: boolean;
    sortValue?: (row: T) => string | number | null | undefined;
    align?: "start" | "center" | "end";
    width?: string;
    headerClass?: string;
    cellClass?: string;
    sortTestId?: string;
}

export interface UseTableStateOptions<T, F extends Record<string, unknown>> {
    rows: MaybeRefOrGetter<readonly T[]>;
    columns: MaybeRefOrGetter<readonly TableColumn<T>[]>;
    rowKey: (row: T) => string;
    filters?: MaybeRefOrGetter<F>;
    filter?: (row: T, filters: F) => boolean;
    initialSort?: TableSortState | null;
    selectable?: (row: T) => boolean;
    initialSelectedKeys?: Iterable<string>;
}

function compareValues(
    left: string | number | null | undefined,
    right: string | number | null | undefined,
): number {
    if (left == null && right == null) return 0;
    if (left == null) return -1;
    if (right == null) return 1;
    if (typeof left === "number" && typeof right === "number") return left - right;
    return String(left).localeCompare(String(right));
}

/**
 * 表格视图状态：筛选、排序、多选。
 *
 * <p>只描述「怎么筛、怎么排、选了谁」，不内置成员 / 凭据等业务规则。筛选谓词由调用方通过
 * `filter` 注入，列定义由调用方通过 `columns` 注入；换一张表只换数据与谓词。</p>
 */
export function useTableState<T, F extends Record<string, unknown> = Record<string, never>>(
    options: UseTableStateOptions<T, F>,
) {
    const sort = ref<TableSortState | null>(options.initialSort ?? null);
    const selectedKeys = ref<Set<string>>(
        options.initialSelectedKeys ? new Set(options.initialSelectedKeys) : new Set<string>(),
    );

    const filteredRows = computed(() => {
        const allRows = toValue(options.rows);
        if (!options.filter) return [...allRows];
        const filters = options.filters ? toValue(options.filters) : ({} as F);
        return allRows.filter((row) => options.filter?.(row, filters) ?? true);
    });

    const sortedRows = computed(() => {
        const state = sort.value;
        if (!state) return filteredRows.value;
        const column = toValue(options.columns).find((entry) => entry.key === state.key);
        if (!column?.sortable) return filteredRows.value;
        const direction = state.direction === "asc" ? 1 : -1;
        const valueOf = (row: T) => {
            if (column.sortValue) return column.sortValue(row);
            const value = (row as Record<string, unknown>)[column.key];
            return typeof value === "string" || typeof value === "number" ? value : null;
        };
        return [...filteredRows.value].sort(
            (left, right) => compareValues(valueOf(left), valueOf(right)) * direction,
        );
    });

    function isSelectable(row: T): boolean {
        return options.selectable ? options.selectable(row) : true;
    }

    function isSelected(row: T): boolean {
        return selectedKeys.value.has(options.rowKey(row));
    }

    function setSelectedKeys(keys: Iterable<string>): void {
        selectedKeys.value = new Set(keys);
    }

    function clearSelection(): void {
        selectedKeys.value = new Set();
    }

    function toggleRow(row: T, checked?: boolean): void {
        const key = options.rowKey(row);
        const next = new Set(selectedKeys.value);
        const shouldSelect = checked ?? !next.has(key);
        if (shouldSelect && !isSelectable(row)) return;
        if (shouldSelect) next.add(key);
        else next.delete(key);
        selectedKeys.value = next;
    }

    function toggleAll(checked: boolean): void {
        selectedKeys.value = checked
            ? new Set(filteredRows.value.filter(isSelectable).map((row) => options.rowKey(row)))
            : new Set();
    }

    const selectedRows = computed(() =>
        filteredRows.value.filter((row) => selectedKeys.value.has(options.rowKey(row))),
    );
    const selectedCount = computed(() => selectedRows.value.length);
    const allSelected = computed(() => {
        const selectableRows = filteredRows.value.filter(isSelectable);
        return (
            selectableRows.length > 0 &&
            selectableRows.every((row) => selectedKeys.value.has(options.rowKey(row)))
        );
    });
    const someSelected = computed(
        () => selectedRows.value.filter(isSelectable).length > 0 && !allSelected.value,
    );

    const sortKey = computed(() => sort.value?.key ?? null);
    const sortDirection = computed<TableSortDirection | null>(() => sort.value?.direction ?? null);

    function toggleSort(key: string): void {
        const column = toValue(options.columns).find((entry) => entry.key === key);
        if (!column?.sortable) return;
        if (sort.value?.key === key) {
            sort.value = {
                key,
                direction: sort.value.direction === "asc" ? "desc" : "asc",
            };
            return;
        }
        sort.value = { key, direction: "asc" };
    }

    function clearSort(): void {
        sort.value = null;
    }

    function ariaSort(key: string): "ascending" | "descending" | "none" {
        if (sort.value?.key !== key) return "none";
        return sort.value.direction === "asc" ? "ascending" : "descending";
    }

    watch(
        () => toValue(options.rows).map((row) => options.rowKey(row)),
        (keys) => {
            const live = new Set(keys);
            const next = new Set([...selectedKeys.value].filter((key) => live.has(key)));
            if (next.size !== selectedKeys.value.size) selectedKeys.value = next;
        },
    );

    return {
        sortKey,
        sortDirection,
        filteredRows,
        rows: sortedRows,
        toggleSort,
        clearSort,
        ariaSort,
        selectedKeys,
        selectedRows,
        selectedCount,
        allSelected,
        someSelected,
        isSelected,
        isSelectable,
        toggleRow,
        toggleAll,
        setSelectedKeys,
        clearSelection,
    };
}
