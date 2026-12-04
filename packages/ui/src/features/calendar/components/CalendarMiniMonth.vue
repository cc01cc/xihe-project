<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { ChevronLeft, ChevronRight } from "@lucide/vue";
import { useI18n } from "vue-i18n";
import { Button } from "../../../components/ui/button";
import {
    buildCalendarBusySegments,
    calendarMonthCells,
    monthLabel,
    weekdayLabels,
} from "./calendarTime";
import type { CalendarBusyBlock } from "./calendarTypes";

const { t, locale } = useI18n();

const props = defineProps<{
    anchor: Date;
    busyBlocks?: CalendarBusyBlock[];
}>();
const emit = defineEmits<{
    select: [date: Date];
}>();

const viewMonth = ref(new Date(props.anchor.getFullYear(), props.anchor.getMonth(), 1));
const cells = computed(() => calendarMonthCells(viewMonth.value));
const busySegments = computed(() =>
    buildCalendarBusySegments(
        props.busyBlocks ?? [],
        cells.value.map((cell) => cell.date),
    ),
);
const weekdayShortLabels = computed(() => weekdayLabels(locale.value, "narrow"));

watch(
    () => props.anchor,
    (value) => {
        const next = new Date(value.getFullYear(), value.getMonth(), 1);
        if (next.getTime() !== viewMonth.value.getTime()) viewMonth.value = next;
    },
);

function shiftMonth(amount: number): void {
    viewMonth.value = new Date(
        viewMonth.value.getFullYear(),
        viewMonth.value.getMonth() + amount,
        1,
    );
}
</script>

<template>
    <aside
        class="min-w-0 rounded-lg border border-border bg-card p-2.5"
        data-testid="calendar-mini-month"
        :aria-label="t('workspaceNav.calendarPage.miniMonth.label')"
    >
        <div class="flex items-center justify-between gap-1">
            <h3 class="min-w-0 truncate text-sm font-medium">
                {{ monthLabel(viewMonth, locale) }}
            </h3>
            <div class="flex shrink-0 items-center">
                <Button
                    variant="ghost"
                    size="icon-xs"
                    type="button"
                    :aria-label="t('workspaceNav.calendarPage.miniMonth.previous')"
                    data-testid="calendar-mini-prev"
                    @click="shiftMonth(-1)"
                >
                    <ChevronLeft aria-hidden="true" />
                </Button>
                <Button
                    variant="ghost"
                    size="icon-xs"
                    type="button"
                    :aria-label="t('workspaceNav.calendarPage.miniMonth.next')"
                    data-testid="calendar-mini-next"
                    @click="shiftMonth(1)"
                >
                    <ChevronRight aria-hidden="true" />
                </Button>
            </div>
        </div>

        <div class="mt-2 grid grid-cols-7 gap-0.5 text-center text-[10px] text-muted-foreground">
            <span v-for="(label, index) in weekdayShortLabels" :key="`${label}-${index}`">
                {{ label }}
            </span>
        </div>
        <div class="mt-1 grid grid-cols-7 gap-0.5">
            <button
                v-for="cell in cells"
                :key="cell.key"
                type="button"
                class="flex h-7 min-w-0 flex-col items-center justify-center rounded text-[11px] transition-colors hover:bg-muted focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                :class="
                    cell.inMonth
                        ? cell.isToday
                            ? 'bg-primary text-primary-foreground'
                            : 'text-foreground'
                        : 'calendar-mini-day-outside'
                "
                :data-out-of-month="cell.inMonth ? 'false' : 'true'"
                :data-testid="`calendar-mini-day-${cell.key}`"
                :aria-label="
                    cell.isToday
                        ? t('workspaceNav.calendarSidebar.todayLabel', { date: cell.key })
                        : cell.key
                "
                @click="emit('select', cell.date)"
            >
                <span>{{ cell.date.getDate() }}</span>
                <span
                    v-if="busySegments.some((segment) => segment.dayKey === cell.key)"
                    class="h-0.5 w-3 rounded bg-selected-indicator"
                    aria-hidden="true"
                />
            </button>
        </div>
        <button
            type="button"
            class="mt-2 w-full rounded border border-border px-2 py-0.5 text-[11px] text-muted-foreground hover:bg-muted focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
            data-testid="calendar-mini-today"
            @click="emit('select', new Date())"
        >
            {{ t("workspaceNav.calendarPage.today") }}
        </button>
    </aside>
</template>

<style scoped>
/*
 * Out-of-month dates are still readable controls, not disabled text. The old
 * `text-muted-foreground/50` produced #555d6b on #101828 (2.67:1) in dark slate;
 * the full muted token keeps the hierarchy while staying above 4.5:1 on every
 * palette (see tokenContrast.spec.ts).
 */
.calendar-mini-day-outside {
    color: var(--muted-foreground);
}
</style>
