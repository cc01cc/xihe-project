<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { calendarMonthCells, buildCalendarDayLayouts, weekdayLabels } from "./calendarTime";
import type { CalendarEventRow } from "./calendarTypes";

const { t, locale } = useI18n();

const props = defineProps<{
    events: CalendarEventRow[];
    anchor: Date;
}>();
const emit = defineEmits<{
    select: [date: Date];
}>();

const cells = computed(() => calendarMonthCells(props.anchor));
const layouts = computed(() =>
    buildCalendarDayLayouts(
        props.events,
        cells.value.map((cell) => cell.date),
    ),
);
const weekdayShortLabels = computed(() => weekdayLabels(locale.value, "narrow"));

function segmentsFor(key: string) {
    return layouts.value.find((layout) => layout.key === key)?.segments ?? [];
}

function eventSummary(key: string): string[] {
    return segmentsFor(key)
        .map((segment) => segment.event.title)
        .filter((title, index, titles) => titles.indexOf(title) === index);
}
</script>

<template>
    <div class="flex min-w-0 flex-col gap-2" data-testid="calendar-month-view">
        <p
            v-if="events.length === 0"
            class="rounded-md bg-muted/30 px-3 py-2 text-xs text-muted-foreground"
        >
            <span class="font-medium text-foreground">{{
                t("workspaceNav.calendarPage.month.emptyTitle")
            }}</span>
            · {{ t("workspaceNav.calendarPage.month.emptyBody") }}
        </p>
        <div
            class="min-w-0 overflow-hidden rounded-lg border border-border bg-card"
            data-testid="calendar-month-grid"
            :aria-label="t('workspaceNav.calendarPage.month.grid')"
        >
            <div
                class="grid grid-cols-7 border-b border-border bg-muted/20 text-center text-[11px] text-muted-foreground"
            >
                <span
                    v-for="(label, index) in weekdayShortLabels"
                    :key="`${label}-${index}`"
                    class="border-r border-border py-1.5 last:border-r-0"
                >
                    {{ label }}
                </span>
            </div>
            <div class="grid grid-cols-7">
                <button
                    v-for="cell in cells"
                    :key="cell.key"
                    type="button"
                    class="flex min-h-24 min-w-0 flex-col gap-1 border-b border-r border-border p-1.5 text-left transition-colors last:border-r-0 hover:bg-muted/40 focus-visible:z-10 focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                    :class="
                        cell.inMonth
                            ? cell.isToday
                                ? 'bg-primary/10'
                                : 'bg-card'
                            : 'bg-muted/20 text-muted-foreground'
                    "
                    :data-testid="`calendar-month-day-${cell.key}`"
                    :data-in-month="cell.inMonth ? 'true' : 'false'"
                    :aria-label="
                        cell.isToday
                            ? t('workspaceNav.calendarPage.month.todayDate', { date: cell.key })
                            : cell.key
                    "
                    @click="emit('select', cell.date)"
                >
                    <span
                        class="flex size-5 shrink-0 items-center justify-center rounded-full text-[11px] font-semibold"
                        :class="cell.isToday ? 'bg-primary text-primary-foreground' : ''"
                    >
                        {{ cell.date.getDate() }}
                    </span>
                    <span
                        v-for="title in eventSummary(cell.key).slice(0, 2)"
                        :key="title"
                        class="block w-full truncate rounded bg-selected-bg px-1 py-0.5 text-[10px] text-selected-fg"
                        :data-testid="`calendar-month-event-${cell.key}-${title}`"
                    >
                        {{ title }}
                    </span>
                    <span
                        v-if="eventSummary(cell.key).length > 2"
                        class="text-[10px] text-muted-foreground"
                    >
                        +{{ eventSummary(cell.key).length - 2 }}
                        {{ t("workspaceNav.calendarPage.month.more") }}
                    </span>
                </button>
            </div>
        </div>
    </div>
</template>
