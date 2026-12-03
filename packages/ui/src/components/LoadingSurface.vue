<script setup lang="ts">
/**
 * Shared loading surface: one status line for assistive tech plus a layout-shaped
 * skeleton for sighted users. It deliberately does not own data or copy beyond the
 * caller-provided label, so every async panel can reuse the same motion vocabulary
 * without inventing another spinner.
 */
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import MotionStateIcon from "./MotionStateIcon.vue";

const props = withDefaults(
    defineProps<{
        label?: string;
        rows?: number;
        compact?: boolean;
        testid?: string;
    }>(),
    {
        rows: 3,
        compact: false,
        testid: "loading-surface",
    },
);

const { t } = useI18n();
const text = computed(() => props.label ?? t("common.loading"));
const rowCount = computed(() => Math.max(1, Math.floor(props.rows)));
const widths = ["w-1/3", "w-2/3", "w-1/2", "w-3/4", "w-2/5"];
</script>

<template>
    <div
        :data-testid="props.testid"
        role="status"
        aria-live="polite"
        :class="compact ? 'p-2' : 'p-4'"
    >
        <p
            class="flex items-center gap-2 text-sm text-muted-foreground"
            :class="compact ? 'text-xs' : 'text-sm'"
        >
            <MotionStateIcon state="running" :size="compact ? 'size-3.5' : 'size-4'" />
            {{ text }}
        </p>
        <div :class="compact ? 'mt-2 space-y-1.5' : 'mt-3 space-y-2'" aria-hidden="true">
            <div
                v-for="index in rowCount"
                :key="index"
                class="h-4 rounded bg-muted/50 animate-pulse motion-reduce:animate-none"
                :class="widths[(index - 1) % widths.length]"
            />
        </div>
    </div>
</template>
