<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import {
    buildCalendarDayLayouts,
    calendarMonthCells,
    eventClockLabel,
    weekdayLabels,
} from "./calendarTime";
import {
    ACTUAL_SOURCE_LABEL_KEYS,
    STATUS_LABEL_KEYS,
    type CalendarActualSource,
    type CalendarEventRow,
    type CalendarStatus,
} from "./calendarTypes";

const { t, locale } = useI18n();

const props = defineProps<{
    events: CalendarEventRow[];
    anchor: Date;
    selectedKey?: string;
    showEventTime?: boolean;
    emptyTitle?: string;
    emptyBody?: string;
    showEventStatus?: boolean;
    showEventSource?: boolean;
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

function eventSummary(key: string): Array<{
    id: string;
    label: string;
    mobileLabel: string;
    status: string;
    source: string;
    statusCode: CalendarStatus;
    sourceCode: CalendarActualSource | null;
}> {
    const rows = new Map<
        string,
        {
            id: string;
            label: string;
            mobileLabel: string;
            status: string;
            source: string;
            statusCode: CalendarStatus;
            sourceCode: CalendarActualSource | null;
        }
    >();
    for (const segment of segmentsFor(key)) {
        if (rows.has(segment.event.id)) continue;
        const label = props.showEventTime
            ? `${eventClockLabel(segment.event)} · ${segment.event.title}`
            : segment.event.title;
        rows.set(segment.event.id, {
            id: segment.event.id,
            label,
            mobileLabel: segment.event.title,
            status: t(STATUS_LABEL_KEYS[segment.event.status]),
            source: segment.event.actualSource
                ? t(ACTUAL_SOURCE_LABEL_KEYS[segment.event.actualSource])
                : "",
            statusCode: segment.event.status,
            sourceCode: segment.event.actualSource,
        });
    }
    return [...rows.values()];
}

const SOURCE_ORDER: readonly CalendarActualSource[] = [
    "human_confirmed",
    "agent_reported",
    "linked_run",
    "system_observed",
];

function sourceDotClass(source: CalendarActualSource): string {
    switch (source) {
        case "human_confirmed":
            return "bg-emerald-500";
        case "agent_reported":
            return "bg-sky-500";
        case "system_observed":
            return "bg-teal-500";
        default:
            return "bg-violet-500";
    }
}

const sourceLegend = computed(() => {
    const present = new Set(
        props.events
            .map((event) => event.actualSource)
            .filter((source): source is CalendarActualSource => source !== null),
    );
    return SOURCE_ORDER.filter((source) => present.has(source)).map((source) => ({
        source,
        label: t(ACTUAL_SOURCE_LABEL_KEYS[source]),
        dotClass: sourceDotClass(source),
    }));
});

function dayAriaLabel(cell: { key: string; isToday: boolean }): string {
    const base = cell.isToday
        ? t("workspaceNav.calendarPage.month.todayDate", { date: cell.key })
        : cell.key;
    const events = eventSummary(cell.key)
        .map((row) => [row.mobileLabel, row.status, row.source].filter(Boolean).join(" · "))
        .join("; ");
    return events ? `${base}: ${events}` : base;
}

function chipClass(eventStatus: CalendarStatus, actualSource: CalendarActualSource | null): string {
    if (actualSource) {
        if (actualSource === "human_confirmed") {
            return "bg-emerald-500/15 text-emerald-900 dark:text-emerald-100 ring-emerald-500/30";
        }
        if (actualSource === "agent_reported") {
            return "bg-sky-500/15 text-sky-900 dark:text-sky-100 ring-sky-500/30";
        }
        if (actualSource === "system_observed") {
            return "bg-teal-500/15 text-teal-900 dark:text-teal-100 ring-teal-500/30";
        }
        return "bg-violet-500/15 text-violet-900 dark:text-violet-100 ring-violet-500/30";
    }
    if (eventStatus === "proposed") {
        return "bg-amber-500/15 text-amber-900 dark:text-amber-100 ring-amber-500/30";
    }
    if (eventStatus === "declined" || eventStatus === "cancelled") {
        return "bg-muted text-foreground ring-border line-through";
    }
    return "bg-primary/10 text-foreground ring-primary/25";
}
</script>

<template>
    <div class="flex min-w-0 flex-col gap-2" data-testid="calendar-month-view">
        <p
            v-if="events.length === 0"
            class="rounded-md bg-muted/30 px-3 py-2 text-xs text-muted-foreground"
        >
            <span class="font-medium text-foreground">{{
                emptyTitle ?? t("workspaceNav.calendarPage.month.emptyTitle")
            }}</span>
            · {{ emptyBody ?? t("workspaceNav.calendarPage.month.emptyBody") }}
        </p>
        <div
            v-if="showEventSource && sourceLegend.length > 0"
            class="flex flex-wrap items-center gap-x-3 gap-y-1 px-1 text-[11px] text-muted-foreground"
            data-testid="calendar-source-legend"
            role="group"
            :aria-label="t('workspaceNav.calendarPage.actualHint')"
        >
            <span
                v-for="item in sourceLegend"
                :key="item.source"
                class="inline-flex items-center gap-1"
            >
                <span class="size-1.5 rounded-full" :class="item.dotClass" aria-hidden="true" />
                <span>{{ item.label }}</span>
            </span>
        </div>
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
                    :class="[
                        cell.inMonth
                            ? cell.isToday
                                ? 'bg-primary/10'
                                : 'bg-card'
                            : 'bg-muted/20 text-muted-foreground',
                        selectedKey === cell.key ? 'ring-2 ring-selected-indicator ring-inset' : '',
                    ]"
                    :data-testid="`calendar-month-day-${cell.key}`"
                    :data-in-month="cell.inMonth ? 'true' : 'false'"
                    :aria-pressed="selectedKey === cell.key"
                    :aria-label="dayAriaLabel(cell)"
                    @click="emit('select', cell.date)"
                >
                    <span
                        class="flex size-5 shrink-0 items-center justify-center rounded-full text-[11px] font-semibold"
                        :class="cell.isToday ? 'bg-primary text-primary-foreground' : ''"
                    >
                        {{ cell.date.getDate() }}
                    </span>
                    <span
                        v-for="row in eventSummary(cell.key).slice(0, 2)"
                        :key="row.id"
                        class="block w-full min-w-0 rounded px-1 py-0.5 text-[10px] ring-1 ring-inset"
                        :class="chipClass(row.statusCode, row.sourceCode)"
                        :data-testid="`calendar-month-event-${cell.key}-${row.id}`"
                        :aria-label="
                            [row.label, row.status, row.source].filter(Boolean).join(' · ')
                        "
                        :title="[row.label, row.status, row.source].filter(Boolean).join(' · ')"
                    >
                        <span class="block truncate sm:hidden">{{ row.mobileLabel }}</span>
                        <span class="hidden truncate sm:block">
                            {{ row.label }}
                            <span v-if="showEventStatus" class="ml-1 font-medium opacity-80">{{
                                row.status
                            }}</span>
                            <span v-if="showEventSource && row.source" class="ml-1 opacity-80"
                                >· {{ row.source }}</span
                            >
                        </span>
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
