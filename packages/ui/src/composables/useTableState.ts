import { computed, ref, toValue, watch, type MaybeRefOrGetter, type Ref } from "vue";

export type TableSortDirection = "asc" | "desc";

export interface TableSortState {
    key: string;
    direction: TableSortDirection;
}

export type TableSelectionState = "none" | "some" | "all";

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
    initialFilters?: F;
    filter?: (row: T, filters: F) => boolean;
    pruneSelectionOnFilterChange?: boolean;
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
 * 计算表头三态：调用方只传入可选行。
 *
 * <p>不可选行在进入本函数前已被剔除，因此既不计入分母，也不计入分子；
 * 外部选择集里混入不可选行时，不会把「全选」判定拉高。</p>
 */
export function resolveTableSelectionState<T>(
    rows: readonly T[],
    selectedKeys: ReadonlySet<string>,
    rowKey: (row: T) => string,
): TableSelectionState {
    let selectedCount = 0;
    for (const row of rows) {
        if (selectedKeys.has(rowKey(row))) selectedCount += 1;
    }
    if (selectedCount === 0) return "none";
    return selectedCount === rows.length ? "all" : "some";
}

/** 当前行的完整键集合。 */
export function selectAllTableKeys<T>(rows: readonly T[], rowKey: (row: T) => string): Set<string> {
    const keys = new Set<string>();
    for (const row of rows) {
        keys.add(rowKey(row));
    }
    return keys;
}

/**
 * 表头点击后的下一次选择集：全选态清空；未选或半选都补成全选。
 *
 * <p>这是本原语唯一的三态切换入口，页面组件与 `DataTable` 都只调用它，
 * 不再各自读原生 checkbox 的 `checked`。</p>
 */
export function nextTableSelectionKeys<T>(
    rows: readonly T[],
    selectedKeys: ReadonlySet<string>,
    rowKey: (row: T) => string,
): Set<string> {
    const state = resolveTableSelectionState(rows, selectedKeys, rowKey);
    return state === "all" ? new Set<string>() : selectAllTableKeys(rows, rowKey);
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
    const initialFilters = { ...(options.initialFilters ?? {}) } as F;
    const filters = ref<F>({ ...initialFilters }) as Ref<F>;
    const selectedKeys = ref<Set<string>>(
        options.initialSelectedKeys ? new Set(options.initialSelectedKeys) : new Set<string>(),
    );

    const filteredRows = computed(() => {
        const allRows = toValue(options.rows);
        if (!options.filter) return [...allRows];
        return allRows.filter((row) => options.filter?.(row, filters.value) ?? true);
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
        const allowed = new Set(
            toValue(options.rows)
                .filter(isSelectable)
                .map((row) => options.rowKey(row)),
        );
        selectedKeys.value = new Set([...keys].filter((key) => allowed.has(key)));
    }

    function setFilter<K extends keyof F>(key: K, value: F[K]): void {
        if (Object.is(filters.value[key], value)) return;
        filters.value = { ...filters.value, [key]: value } as F;
    }

    const hasActiveFilters = computed(() => {
        const keys = new Set([
            ...(Object.keys(initialFilters) as Array<keyof F>),
            ...(Object.keys(filters.value) as Array<keyof F>),
        ]);
        return [...keys].some((key) => !Object.is(filters.value[key], initialFilters[key]));
    });

    function clearFilters(): void {
        if (!hasActiveFilters.value) return;
        filters.value = { ...initialFilters } as F;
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

    const selectableRows = computed(() => filteredRows.value.filter(isSelectable));
    const selectionSource = computed(() =>
        options.pruneSelectionOnFilterChange === false ? toValue(options.rows) : filteredRows.value,
    );

    function toggleAll(): void {
        selectedKeys.value = nextTableSelectionKeys(
            selectableRows.value,
            selectedKeys.value,
            options.rowKey,
        );
    }

    const selectionState = computed(() =>
        resolveTableSelectionState(selectableRows.value, selectedKeys.value, options.rowKey),
    );
    const selectedRows = computed(() =>
        selectionSource.value.filter(
            (row) => isSelectable(row) && selectedKeys.value.has(options.rowKey(row)),
        ),
    );
    const selectedCount = computed(() => selectedRows.value.length);
    const allSelected = computed(() => selectionState.value === "all");
    const someSelected = computed(() => selectionState.value === "some");

    const sortKey = computed(() => sort.value?.key ?? null);
    const sortDirection = computed<TableSortDirection | null>(() => sort.value?.direction ?? null);

    function toggleSort(key: string): void {
        const column = toValue(options.columns).find((entry) => entry.key === key);
        if (!column?.sortable) return;
        if (sort.value?.key === key) {
            sort.value = sort.value.direction === "asc" ? { key, direction: "desc" } : null;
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
        () => selectionSource.value.map((row) => options.rowKey(row)),
        (keys) => {
            const live = new Set(keys);
            const next = new Set([...selectedKeys.value].filter((key) => live.has(key)));
            if (next.size !== selectedKeys.value.size) selectedKeys.value = next;
        },
    );

    return {
        sortKey,
        sortDirection,
        filters,
        hasActiveFilters,
        setFilter,
        clearFilters,
        filteredRows,
        rows: sortedRows,
        toggleSort,
        clearSort,
        ariaSort,
        selectedKeys,
        selectionState,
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
