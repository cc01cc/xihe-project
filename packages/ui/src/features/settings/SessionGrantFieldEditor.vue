<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";

import { Button } from "@/components/ui/button";
import { DataTable, type TableColumn } from "@/components/ui/table";

type GrantMode = "inherit" | "none" | "custom";

interface GrantOption {
    id: string;
    label: string;
    detail: string;
    selectable: boolean;
}

const props = withDefaults(
    defineProps<{
        field: string;
        title: string;
        mode: GrantMode;
        options: GrantOption[];
        selectedIds: string[];
        actionsDisabled?: boolean;
    }>(),
    { actionsDisabled: false },
);

const emit = defineEmits<{
    "update:mode": [mode: GrantMode];
    "update:selected-ids": [ids: string[]];
}>();

const { t } = useI18n();

const columns = computed<readonly TableColumn<GrantOption>[]>(() => [
    { key: "label", label: t("sessionSettings.grantOptionColumn") },
]);
const selected = computed(() => new Set(props.selectedIds));

function selectable(option: GrantOption): boolean {
    return option.selectable || selected.value.has(option.id);
}

function disabled(option: GrantOption): boolean {
    return !selectable(option);
}

function useMode(mode: GrantMode): void {
    emit("update:mode", mode);
}

function updateSelected(keys: Set<string>): void {
    emit("update:selected-ids", [...keys]);
}
</script>

<template>
    <div class="space-y-1">
        <div class="flex flex-wrap items-center gap-2">
            <span class="font-medium">{{ title }}</span>
            <Button
                v-for="mode in ['inherit', 'none', 'custom'] as const"
                :key="mode"
                type="button"
                size="xs"
                :variant="props.mode === mode ? 'secondary' : 'outline'"
                :aria-pressed="props.mode === mode"
                :disabled="actionsDisabled && mode !== 'inherit'"
                :data-testid="`session-agent-grant-mode-${field}-${mode}`"
                @click="useMode(mode)"
            >
                {{
                    t(
                        mode === "inherit"
                            ? "sessionSettings.grantModeInherit"
                            : mode === "none"
                              ? "sessionSettings.grantModeNone"
                              : "sessionSettings.grantModeCustom",
                    )
                }}
            </Button>
        </div>
        <DataTable
            v-if="mode === 'custom'"
            :rows="options"
            :columns="columns"
            :row-key="(row: GrantOption) => row.id"
            :selectable="selectable"
            :selected-keys="selected"
            :table-test-id="`session-agent-grant-options-${field}`"
            table-class="w-full table-fixed text-sm"
            table-wrapper-class="overflow-x-auto"
            header-cell-class="px-2 py-2"
            body-cell-class="px-2 py-2"
            :row-select-label="
                (row: GrantOption) =>
                    t(
                        selected.has(row.id)
                            ? 'sessionSettings.grantClearOption'
                            : 'sessionSettings.grantPickOption',
                        { name: row.label },
                    )
            "
            :row-select-test-id="
                (row: GrantOption) => `session-agent-grant-select-${field}-${row.id}`
            "
            :row-select-disabled="disabled"
            :row-select-disabled-title="
                (row: GrantOption) =>
                    disabled(row) ? t('sessionSettings.grantOptionUnavailable') : undefined
            "
            :empty-text="t('sessionSettings.grantNoOptions')"
            empty-mode="row"
            @update:selected-keys="updateSelected"
        >
            <template #cell-label="{ row }">
                <span class="break-all">{{ row.label }}</span>
                <span v-if="row.detail" class="block break-words text-muted-foreground">
                    {{ row.detail }}
                </span>
            </template>
        </DataTable>
    </div>
</template>
