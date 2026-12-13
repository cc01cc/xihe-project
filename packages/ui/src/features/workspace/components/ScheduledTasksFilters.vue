<script setup lang="ts">
import { useI18n } from "vue-i18n";

type StatusFilter = "all" | "active" | "pending" | "done";

/** 定时任务列表的四颗单选筛选 chip（`aria-pressed` 语义，不是 tablist）。 */
defineProps<{
    filter: StatusFilter;
    counts: { all: number; active: number; pending: number; done: number };
}>();

const emit = defineEmits<{ "update:filter": [value: StatusFilter] }>();

const { t } = useI18n();
</script>

<template>
    <div class="mb-4 flex flex-wrap gap-2" data-testid="scheduled-tasks-filters">
        <button
            v-for="option in [
                {
                    key: 'all',
                    label: t('workspace.scheduledTasks.filterAll'),
                    count: counts.all,
                },
                {
                    key: 'active',
                    label: t('workspace.scheduledTasks.filterActive'),
                    count: counts.active,
                },
                {
                    key: 'pending',
                    label: t('workspace.scheduledTasks.filterPending'),
                    count: counts.pending,
                },
                {
                    key: 'done',
                    label: t('workspace.scheduledTasks.filterDone'),
                    count: counts.done,
                },
            ] as Array<{ key: StatusFilter; label: string; count: number }>"
            :key="option.key"
            type="button"
            :aria-pressed="filter === option.key"
            class="rounded-full border px-3 py-1 text-sm transition-colors"
            :class="
                filter === option.key
                    ? 'border-selected-indicator bg-selected-bg text-selected-fg'
                    : 'text-muted-foreground hover:bg-accent/50'
            "
            :data-testid="`scheduled-tasks-filter-${option.key}`"
            @click="emit('update:filter', option.key)"
        >
            {{ option.label }}
            <span>{{ option.count }}</span>
        </button>
    </div>
</template>
