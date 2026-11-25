<script setup lang="ts">
import { useI18n } from "vue-i18n";

/**
 * task-161 / D-1786 面 B：恢复投放队列的位置标记（task-1098 从 `ChatPanel.vue` 逐字外移）。
 * `position` 直接来自 CP，本组件不做任何本地推算。
 */
defineProps<{ entries: ReadonlyArray<{ runId: string; position: number }> }>();

defineEmits<{ jump: [runId: string] }>();

const { t } = useI18n();
</script>

<template>
    <div
        v-if="entries.length > 0"
        data-testid="dispatch-queue-notice"
        class="mx-4 mb-2 flex flex-col gap-1 rounded-lg border border-border bg-muted/40 px-3 py-2 text-sm"
    >
        <div
            v-for="entry in entries"
            :key="entry.runId"
            class="flex items-center justify-between gap-3"
        >
            <span class="min-w-0 truncate text-muted-foreground">
                {{ t("chat.dispatchQueue.ahead", { count: entry.position }) }}
            </span>
            <button
                type="button"
                class="shrink-0 font-medium text-primary transition hover:underline focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                :data-testid="`dispatch-queue-jump-${entry.runId}`"
                @click="$emit('jump', entry.runId)"
            >
                {{ t("chat.dispatchQueue.jump") }}
            </button>
        </div>
    </div>
</template>
