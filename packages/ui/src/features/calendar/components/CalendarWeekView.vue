<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from "vue";
import { Clock3 } from "@lucide/vue";
import { useI18n } from "vue-i18n";
import {
    buildCalendarDayLayouts,
    buildCalendarBusySegments,
    calendarDayKey,
    calendarWeekDays,
    clockLabel,
    eventClockLabel,
    floorScrollMinute,
    resolveWeekInitialScrollTarget,
    sameCalendarDay,
    weekdayLabel,
    type CalendarWeekScrollTarget,
    type CalendarWeekSegment,
} from "./calendarTime";
import type {
    CalendarBusyBlock,
    CalendarEventRow,
    CalendarStatus,
    CalendarViewKind,
} from "./calendarTypes";
import {
    calendarIdentityOf,
    calendarStatusStyle,
    identityAccentClass,
    identityChipClass,
    identityChipStyle,
    sourceIcon,
} from "./calendarIdentity";
import { ACTUAL_SOURCE_LABEL_KEYS, STATUS_LABEL_KEYS } from "./calendarTypes";
import EntityPeekPopover from "../../../components/EntityPeekPopover.vue";
import type { EntityPeekProjection } from "../../../lib/entityPeek";
import { wireEntityRef } from "../../../lib/entityRoutes";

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
const rootRef = ref<HTMLElement | null>(null);
const gridRef = ref<HTMLElement | null>(null);
const scrollTarget = ref<CalendarWeekScrollTarget>(
    resolveWeekInitialScrollTarget(props.events, days.value),
);
let positioned = false;
let pendingAnchorPosition = false;

function findScrollParent(element: HTMLElement): HTMLElement | null {
    let current = element.parentElement;
    while (current) {
        const style = getComputedStyle(current);
        const scrollable = style.overflowY === "auto" || style.overflowY === "scroll";
        if (scrollable && current.scrollHeight > current.clientHeight) return current;
        current = current.parentElement;
    }
    return null;
}

function refreshScrollTarget(): void {
    scrollTarget.value = resolveWeekInitialScrollTarget(props.events, days.value);
}

async function positionInitialScroll(reset = false): Promise<void> {
    if (reset) positioned = false;
    if (positioned) return;
    await nextTick();
    const root = rootRef.value;
    const grid = gridRef.value;
    if (!root || !grid) return;
    const scroller = findScrollParent(root) ?? (document.scrollingElement as HTMLElement | null);
    if (!scroller) {
        positioned = true;
        return;
    }
    const scrollerRect = scroller.getBoundingClientRect();
    const gridRect = grid.getBoundingClientRect();
    if (gridRect.height <= 0) {
        positioned = true;
        return;
    }
    const gridTop = gridRect.top - scrollerRect.top + scroller.scrollTop;
    const targetTop =
        gridTop + (floorScrollMinute(scrollTarget.value.minute) / DAY_MINUTES) * gridRect.height;
    scroller.scrollTop = Math.max(0, targetTop);
    positioned = true;
}

onMounted(() => {
    refreshScrollTarget();
    void positionInitialScroll(true);
});

watch(
    () => props.anchor,
    () => {
        refreshScrollTarget();
        pendingAnchorPosition = true;
        void positionInitialScroll(true);
    },
);

watch(
    () => props.events,
    (next, previous) => {
        refreshScrollTarget();
        if (pendingAnchorPosition) {
            pendingAnchorPosition = false;
            void positionInitialScroll(true);
            return;
        }
        if ((previous?.length ?? 0) === 0 && next.length > 0) {
            void positionInitialScroll(true);
        }
    },
);

function segmentStyle(segment: CalendarWeekSegment): Record<string, string> {
    const top = (segment.startMinute / DAY_MINUTES) * 100;
    const height = ((segment.endMinute - segment.startMinute) / DAY_MINUTES) * 100;
    const left = (segment.lane / segment.laneCount) * 100;
    const width = 100 / segment.laneCount;
    return {
        ...identityChipStyle(calendarIdentityOf(segment.event)),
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

function segmentStatusStyle(event: CalendarEventRow): {
    lineClass: string;
    badgeClass: string;
    mark: string;
    status: CalendarStatus;
} {
    const style = calendarStatusStyle(event.status);
    return {
        lineClass: style.lineClass,
        badgeClass: style.badgeClass,
        mark: style.mark,
        status: event.status,
    };
}

function segmentIdentityChip(event: CalendarEventRow): string {
    const identity = calendarIdentityOf(event);
    return `${identityChipClass(identity)} ${identityAccentClass(identity)}`;
}

function segmentIdentityKey(event: CalendarEventRow): string {
    return calendarIdentityOf(event).key;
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
            .map((refItem) =>
                wireEntityRef({
                    type: refItem.type,
                    id: refItem.id,
                    workspaceId: event.workspaceId,
                }),
            )
            .filter((refItem): refItem is NonNullable<typeof refItem> => refItem !== null),
    };
}

function busyStyle(segment: (typeof busySegments.value)[number]): Record<string, string> {
    return {
        top: `${(segment.startMinute / DAY_MINUTES) * 100}%`,
        height: `max(1rem, ${((segment.endMinute - segment.startMinute) / DAY_MINUTES) * 100}%)`,
    };
}
</script>

<template>
    <div
        ref="rootRef"
        class="flex min-w-0 flex-col gap-2"
        data-testid="calendar-week-view"
        :data-initial-minute="scrollTarget.minute"
        :data-initial-reason="scrollTarget.reason"
    >
        <p
            v-if="events.length === 0"
            class="rounded-md bg-muted/30 px-3 py-2 text-xs text-muted-foreground"
            data-testid="calendar-week-empty-hint"
        >
            <span class="font-medium text-foreground">{{ emptyTitle }}</span>
            · {{ emptyBody }}
        </p>
        <div
            ref="gridRef"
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
                    <EntityPeekPopover
                        v-for="segment in layout.segments"
                        :key="`${segment.event.id}-${segment.dayKey}`"
                        :ref-value="{
                            kind: 'calendar',
                            id: segment.event.id,
                            workspaceId: segment.event.workspaceId,
                        }"
                        :projection="eventPeek(segment.event)"
                    >
                        <button
                            type="button"
                            class="absolute z-10 min-w-0 cursor-pointer overflow-hidden rounded border border-l-2 px-1 py-0.5 text-left text-[11px] leading-tight shadow-sm focus-visible:z-20 focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                            :class="[
                                segmentIdentityChip(segment.event),
                                segmentStatusStyle(segment.event).lineClass,
                            ]"
                            :style="segmentStyle(segment)"
                            :data-testid="segmentTestId(segment)"
                            :data-calendar-identity="segmentIdentityKey(segment.event)"
                            :data-status="segment.event.status"
                            :data-starts-at="segment.event.startsAt"
                            :data-continues-before="segment.continuesBefore ? 'true' : 'false'"
                            :data-continues-after="segment.continuesAfter ? 'true' : 'false'"
                            :title="`${segment.event.title} ${segment.event.startsAt} – ${segment.event.endsAt}`"
                            :aria-label="eventAriaLabel(segment.event.title)"
                            data-entity-peek-trigger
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
                            <span
                                class="mt-0.5 flex min-w-0 flex-wrap items-center gap-1 text-[9px]"
                            >
                                <span
                                    class="truncate rounded border border-border bg-card px-1"
                                    :data-testid="`calendar-week-event-status-${segment.event.id}-${segment.dayKey}`"
                                >
                                    {{ t(STATUS_LABEL_KEYS[segment.event.status]) }}
                                </span>
                                <span aria-hidden="true">{{
                                    segmentStatusStyle(segment.event).mark
                                }}</span>
                                <span
                                    v-if="segment.event.actualSource"
                                    class="inline-flex min-w-0 items-center gap-0.5 rounded border border-border bg-card px-1"
                                    :data-testid="`calendar-week-event-source-${segment.event.id}-${segment.dayKey}`"
                                >
                                    <span aria-hidden="true">{{
                                        sourceIcon(segment.event.actualSource)
                                    }}</span>
                                    <span class="truncate">
                                        {{
                                            t(ACTUAL_SOURCE_LABEL_KEYS[segment.event.actualSource])
                                        }}
                                    </span>
                                </span>
                            </span>
                        </button>
                    </EntityPeekPopover>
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
