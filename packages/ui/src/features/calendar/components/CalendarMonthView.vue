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
    ACTUAL_SOURCE_ICON,
    calendarIdentityOf,
    calendarStatusStyle,
    identityChipClass,
    identityChipStyle,
    identityDotClass,
    sourceIcon,
} from "./calendarIdentity";
import {
    ACTUAL_SOURCE_LABEL_KEYS,
    STATUS_LABEL_KEYS,
    type CalendarActualSource,
    type CalendarEventRow,
} from "./calendarTypes";
import EntityPeekPopover from "../../../components/EntityPeekPopover.vue";
import type { EntityPeekProjection } from "../../../lib/entityPeek";
import { wireEntityRef } from "../../../lib/entityRoutes";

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
    open: [eventId: string];
}>();

const cells = computed(() => calendarMonthCells(props.anchor));
const layouts = computed(() =>
    buildCalendarDayLayouts(
        props.events,
        cells.value.map((cell) => cell.date),
    ),
);
const weekdayShortLabels = computed(() => weekdayLabels(locale.value, "narrow"));
const SOURCE_ORDER = Object.keys(ACTUAL_SOURCE_ICON) as CalendarActualSource[];

interface MonthEventRow {
    id: string;
    label: string;
    mobileLabel: string;
    status: string;
    statusBadgeClass: string;
    source: string;
    sourceIcon: string;
    identityDotClass: string;
    identityChipClass: string;
    identityChipStyle: Record<string, string>;
    statusClass: string;
    statusMark: string;
    event: CalendarEventRow;
}

function segmentsFor(key: string) {
    return layouts.value.find((layout) => layout.key === key)?.segments ?? [];
}

function eventSummary(key: string): MonthEventRow[] {
    const rows = new Map<string, MonthEventRow>();
    for (const segment of segmentsFor(key)) {
        if (rows.has(segment.event.id)) continue;
        rows.set(segment.event.id, rowFor(segment.event));
    }
    return [...rows.values()];
}

function rowFor(event: CalendarEventRow): MonthEventRow {
    const identity = calendarIdentityOf(event);
    const statusStyle = calendarStatusStyle(event.status);
    return {
        id: event.id,
        label: props.showEventTime ? `${eventClockLabel(event)} · ${event.title}` : event.title,
        mobileLabel: event.title,
        status: t(STATUS_LABEL_KEYS[event.status]),
        statusBadgeClass: statusStyle.badgeClass,
        source: event.actualSource ? t(ACTUAL_SOURCE_LABEL_KEYS[event.actualSource]) : "",
        sourceIcon: sourceIcon(event.actualSource),
        identityDotClass: identityDotClass(identity),
        identityChipClass: identityChipClass(identity),
        identityChipStyle: identityChipStyle(identity),
        statusClass: statusStyle.chipClass,
        statusMark: statusStyle.mark,
        event,
    };
}

function eventPeek(event: CalendarEventRow): EntityPeekProjection {
    const sourceLabel = event.actualSource ? t(ACTUAL_SOURCE_LABEL_KEYS[event.actualSource]) : null;
    return {
        kind: "calendar",
        id: event.id,
        workspaceId: event.workspaceId,
        title: event.title,
        subtitle: sourceLabel,
        status: event.status,
        statusLabel: t(STATUS_LABEL_KEYS[event.status]),
        summary: event.conclusion ?? event.description,
        timeLabel: `${eventClockLabel(event)} · ${event.timezone}`,
        participants: event.participants.map(
            (participant) =>
                participant.label ?? t("workspaceNav.calendarPage.event.memberFallback"),
        ),
        refs: event.refs
            .map((ref) =>
                wireEntityRef({ type: ref.type, id: ref.id, workspaceId: event.workspaceId }),
            )
            .filter((ref): ref is NonNullable<typeof ref> => ref !== null),
    };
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
        icon: ACTUAL_SOURCE_ICON[source],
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
</script>

<template>
    <div class="flex min-w-0 flex-col gap-2" data-testid="calendar-month-view">
        <p
            v-if="events.length === 0"
            class="max-w-3xl rounded-md bg-muted/30 px-3 py-2 text-xs text-muted-foreground"
            data-testid="calendar-month-empty"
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
                <span class="font-medium" aria-hidden="true">{{ item.icon }}</span>
                <span>{{ item.label }}</span>
            </span>
        </div>
        <div class="w-full max-w-7xl 2xl:mx-auto" data-testid="calendar-month-grid-frame">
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
                    <div
                        v-for="cell in cells"
                        :key="cell.key"
                        class="flex min-w-0 flex-col gap-1 border-b border-r border-border p-1.5 text-left transition-colors last:border-r-0 hover:bg-muted/40 focus-visible:z-10 focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                        :class="[
                            eventSummary(cell.key).length > 0 ? 'min-h-24' : 'min-h-16',
                            cell.inMonth
                                ? cell.isToday
                                    ? 'bg-primary/10'
                                    : 'bg-card'
                                : 'bg-muted/20 text-muted-foreground',
                            selectedKey === cell.key
                                ? 'ring-2 ring-selected-indicator ring-inset'
                                : '',
                        ]"
                        :data-testid="`calendar-month-day-${cell.key}`"
                        :data-in-month="cell.inMonth ? 'true' : 'false'"
                        @click="emit('select', cell.date)"
                    >
                        <button
                            type="button"
                            class="flex size-5 shrink-0 items-center justify-center rounded-full text-[11px] font-semibold focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                            :class="cell.isToday ? 'bg-primary text-primary-foreground' : ''"
                            :data-testid="`calendar-month-date-${cell.key}`"
                            :aria-current="selectedKey === cell.key ? 'date' : undefined"
                            :aria-label="dayAriaLabel(cell)"
                            @click.stop="emit('select', cell.date)"
                        >
                            {{ cell.date.getDate() }}
                        </button>
                        <EntityPeekPopover
                            v-for="row in eventSummary(cell.key).slice(0, 2)"
                            :key="row.id"
                            :ref-value="{
                                kind: 'calendar',
                                id: row.id,
                                workspaceId: row.event.workspaceId,
                            }"
                            :projection="eventPeek(row.event)"
                        >
                            <button
                                type="button"
                                class="block w-full min-w-0 rounded border px-1 py-0.5 text-left text-[10px]"
                                :class="[row.identityChipClass, row.statusClass]"
                                :style="row.identityChipStyle"
                                :data-testid="`calendar-month-event-${cell.key}-${row.id}`"
                                :aria-label="
                                    [row.label, row.status, row.source].filter(Boolean).join(' · ')
                                "
                                :title="
                                    [row.label, row.status, row.source].filter(Boolean).join(' · ')
                                "
                                data-entity-peek-trigger
                                @click.stop="emit('open', row.id)"
                            >
                                <span class="flex min-w-0 items-center gap-1">
                                    <span
                                        class="size-1.5 shrink-0 rounded-full"
                                        :class="row.identityDotClass"
                                        aria-hidden="true"
                                    />
                                    <span class="block truncate sm:hidden">{{
                                        row.mobileLabel
                                    }}</span>
                                    <span class="hidden min-w-0 flex-1 truncate sm:block">
                                        {{ row.label }}
                                    </span>
                                    <span
                                        class="shrink-0 text-muted-foreground"
                                        aria-hidden="true"
                                        >{{ row.statusMark }}</span
                                    >
                                </span>
                                <span
                                    class="mt-0.5 flex min-w-0 flex-wrap items-center gap-1 text-[9px] text-muted-foreground"
                                >
                                    <span
                                        class="truncate rounded border border-border bg-card px-1"
                                        :data-testid="`calendar-month-event-status-${cell.key}-${row.id}`"
                                    >
                                        {{ row.status }}
                                    </span>
                                    <span v-if="showEventSource && row.source">
                                        <span
                                            class="inline-flex min-w-0 items-center gap-0.5 rounded border border-border bg-card px-1"
                                            :data-testid="`calendar-month-event-source-${cell.key}-${row.id}`"
                                        >
                                            <span aria-hidden="true">{{ row.sourceIcon }}</span>
                                            <span class="truncate">{{ row.source }}</span>
                                        </span>
                                    </span>
                                </span>
                            </button>
                        </EntityPeekPopover>
                        <span
                            v-if="eventSummary(cell.key).length > 2"
                            class="text-[10px] text-muted-foreground"
                        >
                            +{{ eventSummary(cell.key).length - 2 }}
                            {{ t("workspaceNav.calendarPage.month.more") }}
                        </span>
                    </div>
                </div>
            </div>
        </div>
    </div>
</template>
