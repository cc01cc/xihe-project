<script setup lang="ts">
import { computed } from "vue";
import { Clock3 } from "@lucide/vue";
import { useI18n } from "vue-i18n";
import {
    buildCalendarDayLayouts,
    buildCalendarBusySegments,
    calendarDayKey,
    calendarWeekDays,
    clockLabel,
    sameCalendarDay,
    weekdayLabel,
    type CalendarWeekSegment,
} from "./calendarTime";
import type { CalendarBusyBlock, CalendarEventRow, CalendarViewKind } from "./calendarTypes";

const { t, locale } = useI18n();

const HOUR_HEIGHT_PX = 56;
const DAY_MINUTES = 24 * 60;

const props = defineProps<{
    events: CalendarEventRow[];
    busyBlocks: CalendarBusyBlock[];
    anchor: Date;
    mode?: CalendarViewKind;
}>();
const emit = defineEmits<{
    select: [eventId: string];
}>();

const isActual = computed(() => props.mode === "actual");
const emptyTitle = computed(() =>
    t(
        isActual.value
            ? "workspaceNav.calendarPage.week.emptyActualTitle"
            : "workspaceNav.calendarPage.week.emptyTitle",
    ),
);
const emptyBody = computed(() =>
    t(
        isActual.value
            ? "workspaceNav.calendarPage.week.emptyActualBody"
            : "workspaceNav.calendarPage.week.emptyBody",
    ),
);
const gridLabel = computed(() =>
    t(
        isActual.value
            ? "workspaceNav.calendarPage.week.gridActual"
            : "workspaceNav.calendarPage.week.grid",
    ),
);

const days = computed(() => calendarWeekDays(props.anchor));
const layouts = computed(() => buildCalendarDayLayouts(props.events, days.value));
const busySegments = computed(() => buildCalendarBusySegments(props.busyBlocks, days.value));
const hourRows = Array.from({ length: 24 }, (_, hour) => ({
    hour,
    label: clockLabel(hour * 60),
}));
const bodyHeight = `${HOUR_HEIGHT_PX * 24}px`;
function segmentStyle(segment: CalendarWeekSegment): Record<string, string> {
    const top = (segment.startMinute / DAY_MINUTES) * 100;
    const height = ((segment.endMinute - segment.startMinute) / DAY_MINUTES) * 100;
    const left = (segment.lane / segment.laneCount) * 100;
    const width = 100 / segment.laneCount;
    return {
        top: `${top}%`,
        height: `max(1.5rem, ${height}%)`,
        left: `calc(${left}% + 1px)`,
        width: `calc(${width}% - 2px)`,
    };
}

function segmentTestId(segment: CalendarWeekSegment): string {
    return `calendar-week-event-${segment.event.id}-${segment.dayKey}`;
}

function eventAriaLabel(title: string): string {
    return t(
        isActual.value
            ? "workspaceNav.calendarPage.week.viewActualEvent"
            : "workspaceNav.calendarPage.week.viewEvent",
        { title },
    );
}

function busyStyle(segment: (typeof busySegments.value)[number]): Record<string, string> {
    return {
        top: `${(segment.startMinute / DAY_MINUTES) * 100}%`,
        height: `max(1rem, ${((segment.endMinute - segment.startMinute) / DAY_MINUTES) * 100}%)`,
    };
}
</script>

<template>
    <div class="flex min-w-0 flex-col gap-2" data-testid="calendar-week-view">
        <p
            v-if="events.length === 0"
            class="rounded-md bg-muted/30 px-3 py-2 text-xs text-muted-foreground"
        >
            <span class="font-medium text-foreground">{{ emptyTitle }}</span>
            · {{ emptyBody }}
        </p>
        <div
            class="min-w-0 overflow-hidden rounded-lg border border-border bg-card"
            data-testid="calendar-week-grid"
            :aria-label="gridLabel"
        >
            <div
                class="grid min-w-0 grid-cols-[2.75rem_repeat(7,minmax(0,1fr))] border-b border-border bg-muted/20"
            >
                <div class="border-r border-border p-1 text-[10px] text-muted-foreground">
                    {{ t("workspaceNav.calendarSidebar.localTime") }}
                </div>
                <div
                    v-for="day in days"
                    :key="`header-${calendarDayKey(day)}`"
                    class="min-w-0 border-r border-border px-1 py-1.5 last:border-r-0"
                    :class="
                        sameCalendarDay(day, new Date())
                            ? 'bg-primary/10 text-foreground'
                            : 'text-muted-foreground'
                    "
                    :data-testid="`calendar-week-day-${calendarDayKey(day)}`"
                >
                    <p class="truncate text-[10px]">{{ weekdayLabel(day, locale) }}</p>
                    <p class="text-sm font-semibold leading-tight">{{ day.getDate() }}</p>
                </div>
            </div>

            <div class="grid min-w-0 grid-cols-[2.75rem_repeat(7,minmax(0,1fr))]">
                <div class="border-r border-border" :style="{ height: bodyHeight }">
                    <div
                        v-for="row in hourRows"
                        :key="row.hour"
                        class="flex items-start justify-end border-b border-border/60 pr-1 text-[10px] text-muted-foreground last:border-b-0"
                        :style="{ height: `${HOUR_HEIGHT_PX}px` }"
                    >
                        <span :class="row.hour === 0 ? '' : '-translate-y-1/2'">
                            {{ row.hour === 0 ? "" : row.label }}
                        </span>
                    </div>
                </div>

                <div
                    v-for="layout in layouts"
                    :key="`column-${layout.key}`"
                    class="relative min-w-0 border-r border-border last:border-r-0"
                    :data-testid="`calendar-week-column-${layout.key}`"
                    :style="{ height: bodyHeight }"
                >
                    <div
                        v-for="row in hourRows"
                        :key="`line-${layout.key}-${row.hour}`"
                        class="border-b border-border/40"
                        :style="{ height: `${HOUR_HEIGHT_PX}px` }"
                    />
                    <button
                        v-for="segment in layout.segments"
                        :key="`${segment.event.id}-${segment.dayKey}`"
                        type="button"
                        class="absolute z-10 min-w-0 cursor-pointer overflow-hidden rounded border border-selected-indicator bg-selected-bg px-1 py-0.5 text-left text-[11px] leading-tight text-selected-fg shadow-sm focus-visible:z-20 focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                        :style="segmentStyle(segment)"
                        :data-testid="segmentTestId(segment)"
                        :data-starts-at="segment.event.startsAt"
                        :data-continues-before="segment.continuesBefore ? 'true' : 'false'"
                        :data-continues-after="segment.continuesAfter ? 'true' : 'false'"
                        :title="`${segment.event.title} ${segment.event.startsAt} – ${segment.event.endsAt}`"
                        :aria-label="eventAriaLabel(segment.event.title)"
                        @click="emit('select', segment.event.id)"
                    >
                        <span class="flex min-w-0 items-center gap-0.5">
                            <Clock3 class="size-2.5 shrink-0" aria-hidden="true" />
                            <span class="truncate font-medium">{{ segment.event.title }}</span>
                        </span>
                        <span
                            class="mt-0.5 flex min-w-0 items-center gap-0.5 text-[10px] opacity-80"
                        >
                            <span v-if="segment.continuesBefore" aria-hidden="true">↞</span>
                            <span class="truncate">
                                {{ clockLabel(segment.startMinute) }}–{{
                                    clockLabel(segment.endMinute)
                                }}
                            </span>
                            <span v-if="segment.continuesAfter" aria-hidden="true">↠</span>
                        </span>
                    </button>
                    <span
                        v-for="segment in busySegments.filter((item) => item.dayKey === layout.key)"
                        :key="`busy-${segment.ownerUserId}-${segment.dayKey}-${segment.startsAt}`"
                        class="absolute inset-x-1.5 z-0 rounded-sm border border-dashed border-border bg-muted/60"
                        :style="busyStyle(segment)"
                        :data-testid="`calendar-week-busy-${segment.ownerUserId}-${segment.dayKey}`"
                        :title="`${segment.ownerUserId.slice(0, 8)} · ${segment.availability}`"
                    />
                </div>
            </div>
        </div>
        <p class="text-[10px] text-muted-foreground">
            ↞ {{ t("workspaceNav.calendarPage.week.continuesBefore") }} · ↠
            {{ t("workspaceNav.calendarPage.week.continuesAfter") }}
        </p>
    </div>
</template>
