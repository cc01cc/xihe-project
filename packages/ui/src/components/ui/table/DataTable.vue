<script setup lang="ts" generic="T">
import { computed } from "vue";
import { ArrowDown, ArrowUp, ArrowUpDown } from "@lucide/vue";
import { cn } from "@/lib/utils";
import { Button } from "../button";
import { Empty, EmptyHeader, EmptyTitle } from "../empty";
import LoadingSurface from "../../LoadingSurface.vue";
import {
    nextTableSelectionKeys,
    resolveTableSelectionState,
    type TableColumn,
    type TableSelectionState,
    type TableSortDirection,
} from "../../../composables/useTableState";

interface DataTableProps<T> {
    rows: readonly T[];
    columns: readonly TableColumn<T>[];
    rowKey: (row: T) => string;
    loading?: boolean;
    loadingText?: string;
    emptyText?: string;
    emptyMode?: "block" | "row";
    tableLabel?: string;
    tableTestId?: string;
    emptyTestId?: string;
    wrapperClass?: string;
    tableWrapperClass?: string;
    tableClass?: string;
    headClass?: string;
    headerCellClass?: string;
    bodyCellClass?: string;
    filterBarClass?: string;
    filtersActive?: boolean;
    clearFiltersLabel?: string;
    clearFiltersTestId?: string;
    clearFiltersClass?: string;
    rowClass?: string | ((row: T) => string);
    rowAttrs?: (row: T) => Record<string, string | number | boolean | undefined>;
    selectable?: boolean | ((row: T) => boolean);
    selectedKeys?: ReadonlySet<string>;
    selectAllLabel?: string;
    selectAllTestId?: string;
    rowSelectLabel?: (row: T) => string;
    rowSelectTestId?: (row: T) => string;
    rowSelectDisabled?: (row: T) => boolean;
    rowSelectDisabledTitle?: (row: T) => string | undefined;
    sortKey?: string | null;
    sortDirection?: TableSortDirection | null;
    expandedKeys?: ReadonlySet<string>;
    rowExpandedTestId?: (row: T) => string;
}

const props = withDefaults(defineProps<DataTableProps<T>>(), {
    loading: false,
    emptyMode: "block",
    tableClass: "w-full text-sm",
    headClass: "border-b text-left text-muted-foreground",
    headerCellClass: "px-4 py-2",
    bodyCellClass: "px-4 py-2",
    filterBarClass: "mb-3",
    filtersActive: false,
    clearFiltersClass: "",
});

const emit = defineEmits<{
    (event: "update:selectedKeys", keys: Set<string>): void;
    (event: "sort", key: string): void;
    (event: "clear-filters"): void;
}>();

const selectionEnabled = computed(() => Boolean(props.selectable));
const columnSpan = computed(() => props.columns.length + (selectionEnabled.value ? 1 : 0));
const selectedSet = computed(() => props.selectedKeys ?? new Set<string>());

function isSelectable(row: T): boolean {
    return typeof props.selectable === "function"
        ? props.selectable(row)
        : props.selectable === true;
}

function isRowSelected(row: T): boolean {
    return isSelectable(row) && selectedSet.value.has(props.rowKey(row));
}

function isRowSelectDisabled(row: T): boolean {
    return !isSelectable(row) || (props.rowSelectDisabled?.(row) ?? false);
}

const selectableRows = computed(() => props.rows.filter(isSelectable));
const selectionState = computed<TableSelectionState>(() =>
    resolveTableSelectionState(selectableRows.value, selectedSet.value, props.rowKey),
);
const allSelected = computed(() => selectionState.value === "all");
const someSelected = computed(() => selectionState.value === "some");
const selectAllDisabled = computed(() => selectableRows.value.length === 0);

function toggleAll(): void {
    emit(
        "update:selectedKeys",
        nextTableSelectionKeys(selectableRows.value, selectedSet.value, props.rowKey),
    );
}

function toggleRow(row: T, checked: boolean): void {
    if (checked && !isSelectable(row)) return;
    const next = new Set(selectedSet.value);
    const key = props.rowKey(row);
    if (checked) next.add(key);
    else next.delete(key);
    emit("update:selectedKeys", next);
}

function alignClass(align: TableColumn<T>["align"]): string {
    if (align === "end") return "text-right";
    if (align === "center") return "text-center";
    return "text-left";
}

function headerClass(column: TableColumn<T>): string {
    return cn("font-medium", alignClass(column.align), props.headerCellClass, column.headerClass);
}

function cellClass(column: TableColumn<T>): string {
    return cn(alignClass(column.align), props.bodyCellClass, column.cellClass);
}

function rowClassValue(row: T): string {
    return typeof props.rowClass === "function" ? props.rowClass(row) : (props.rowClass ?? "");
}

function rowBindings(row: T): Record<string, string | number | boolean | undefined> {
    return props.rowAttrs?.(row) ?? {};
}

function cellText(row: T, column: TableColumn<T>): string {
    const value = (row as Record<string, unknown>)[column.key];
    return value == null ? "" : String(value);
}

function ariaSort(key: string): "ascending" | "descending" | "none" {
    if (props.sortKey !== key) return "none";
    if (!props.sortDirection) return "none";
    return props.sortDirection === "asc" ? "ascending" : "descending";
}
</script>

<template>
    <div :class="cn(wrapperClass)">
        <div
            v-if="$slots.filters"
            :class="cn('flex flex-wrap items-end justify-between gap-3', filterBarClass)"
        >
            <div class="min-w-0 flex-1">
                <slot name="filters" />
            </div>
            <Button
                v-if="filtersActive"
                type="button"
                variant="ghost"
                size="sm"
                :class="cn(clearFiltersClass)"
                :data-testid="clearFiltersTestId"
                @click="emit('clear-filters')"
            >
                {{ clearFiltersLabel }}
            </Button>
        </div>
        <slot name="toolbar" />
        <div :class="cn(tableWrapperClass)" :aria-busy="loading ? 'true' : undefined">
            <LoadingSurface
                v-if="loading && rows.length === 0"
                compact
                :rows="2"
                :label="loadingText"
                class="p-4"
            />
            <Empty
                v-else-if="rows.length === 0 && emptyMode === 'block'"
                :data-testid="emptyTestId"
                role="status"
                class="border-dashed p-8 text-sm text-muted-foreground"
            >
                <slot name="empty">
                    <EmptyHeader>
                        <EmptyTitle>{{ emptyText }}</EmptyTitle>
                    </EmptyHeader>
                </slot>
            </Empty>
            <table
                v-else
                :data-testid="tableTestId"
                :aria-label="tableLabel"
                :class="cn(tableClass)"
            >
                <thead :class="cn(headClass)">
                    <tr>
                        <th
                            v-if="selectionEnabled"
                            scope="col"
                            :class="cn(headerCellClass, 'w-10')"
                        >
                            <input
                                type="checkbox"
                                :checked="allSelected"
                                :indeterminate="someSelected"
                                :aria-checked="
                                    selectionState === 'some'
                                        ? 'mixed'
                                        : selectionState === 'all'
                                          ? 'true'
                                          : 'false'
                                "
                                :aria-label="selectAllLabel"
                                :aria-disabled="selectAllDisabled ? 'true' : undefined"
                                :disabled="selectAllDisabled"
                                :data-testid="selectAllTestId"
                                @change="toggleAll()"
                            />
                        </th>
                        <th
                            v-for="column in columns"
                            :key="column.key"
                            scope="col"
                            :style="column.width ? { width: column.width } : undefined"
                            :aria-sort="column.sortable ? ariaSort(column.key) : undefined"
                            :class="headerClass(column)"
                        >
                            <slot :name="`header-${column.key}`" :column="column">
                                <Button
                                    v-if="column.sortable"
                                    type="button"
                                    variant="ghost"
                                    size="xs"
                                    class="inline-flex items-center gap-1 rounded-sm underline-offset-2 hover:underline focus-visible:ring-3 focus-visible:ring-ring/50"
                                    :data-testid="column.sortTestId"
                                    @click="emit('sort', column.key)"
                                >
                                    {{ column.label }}
                                    <ArrowUp
                                        v-if="sortKey === column.key && sortDirection === 'asc'"
                                        aria-hidden="true"
                                        class="size-3.5"
                                    />
                                    <ArrowDown
                                        v-else-if="
                                            sortKey === column.key && sortDirection === 'desc'
                                        "
                                        aria-hidden="true"
                                        class="size-3.5"
                                    />
                                    <ArrowUpDown v-else aria-hidden="true" class="size-3.5" />
                                </Button>
                                <template v-else>{{ column.label }}</template>
                            </slot>
                        </th>
                    </tr>
                </thead>
                <tbody>
                    <template v-for="(row, index) in rows" :key="rowKey(row)">
                        <tr
                            v-bind="rowBindings(row)"
                            :class="cn('border-b last:border-0', rowClassValue(row))"
                        >
                            <td v-if="selectionEnabled" :class="cn(bodyCellClass, 'align-top')">
                                <input
                                    type="checkbox"
                                    :checked="isRowSelected(row)"
                                    :aria-checked="isRowSelected(row) ? 'true' : 'false'"
                                    :aria-disabled="isRowSelectDisabled(row) ? 'true' : undefined"
                                    :disabled="isRowSelectDisabled(row)"
                                    :title="rowSelectDisabledTitle?.(row)"
                                    :aria-label="rowSelectLabel?.(row)"
                                    :data-testid="rowSelectTestId?.(row)"
                                    @change="
                                        toggleRow(row, ($event.target as HTMLInputElement).checked)
                                    "
                                />
                            </td>
                            <td
                                v-for="column in columns"
                                :key="column.key"
                                :class="cellClass(column)"
                            >
                                <slot
                                    :name="`cell-${column.key}`"
                                    :row="row"
                                    :value="cellText(row, column)"
                                    :index="index"
                                >
                                    {{ cellText(row, column) }}
                                </slot>
                            </td>
                        </tr>
                        <tr
                            v-if="expandedKeys?.has(rowKey(row))"
                            :data-testid="rowExpandedTestId?.(row)"
                            class="border-b bg-muted/30 last:border-0"
                        >
                            <td :colspan="columnSpan" :class="bodyCellClass">
                                <slot name="row-expanded" :row="row" :index="index" />
                            </td>
                        </tr>
                    </template>
                    <tr v-if="rows.length === 0" :data-testid="emptyTestId">
                        <td :colspan="columnSpan" class="px-4 py-6 text-sm text-muted-foreground">
                            <Empty role="status" class="border-0 p-0">
                                <slot name="empty">
                                    <EmptyHeader>
                                        <EmptyTitle>{{ emptyText }}</EmptyTitle>
                                    </EmptyHeader>
                                </slot>
                            </Empty>
                        </td>
                    </tr>
                    <slot name="body-extra" />
                </tbody>
                <tfoot v-if="$slots.footer">
                    <slot name="footer" />
                </tfoot>
            </table>
        </div>
    </div>
</template>
