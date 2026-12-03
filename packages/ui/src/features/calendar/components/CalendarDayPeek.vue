<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { Activity, CalendarClock, CheckCircle2, ChevronRight, CircleDot, Link2 } from "@lucide/vue";
import {
    ACTUAL_SOURCE_LABEL_KEYS,
    STATUS_LABEL_KEYS,
    type CalendarEventRow,
} from "./calendarTypes";
import { calendarDayKey, eventClockLabel } from "./calendarTime";
import EntityPeekPopover from "../../../components/EntityPeekPopover.vue";
import type { EntityPeekProjection } from "../../../lib/entityPeek";
import { wireEntityRef } from "../../../lib/entityRoutes";

const { t, locale } = useI18n();

const props = defineProps<{
    events: CalendarEventRow[];
    date: Date;
    focusedEventId?: string;
}>();
const emit = defineEmits<{
    open: [eventId: string];
}>();

const dayKey = computed(() => calendarDayKey(props.date));
const dayEvents = computed(() =>
    props.events.filter((event) => calendarDayKey(new Date(event.startsAt)) === dayKey.value),
);
const dayLabel = computed(() =>
    new Intl.DateTimeFormat(locale.value.startsWith("zh") ? "zh-Hans" : "en", {
        weekday: "long",
        month: "long",
        day: "numeric",
    }).format(props.date),
);

function sourceLabel(event: CalendarEventRow): string | null {
    return event.actualSource ? t(ACTUAL_SOURCE_LABEL_KEYS[event.actualSource]) : null;
}

function sourceIcon(event: CalendarEventRow) {
    if (event.actualSource === "linked_run") return Link2;
    if (event.actualSource === "agent_reported") return CircleDot;
    if (event.actualSource === "system_observed") return Activity;
    if (event.actualSource === "human_confirmed") return CheckCircle2;
    return CalendarClock;
}

function participantNames(event: CalendarEventRow): string {
    if (event.participants.length === 0) {
        return t("workspaceNav.calendarPage.event.noParticipants");
    }
    return event.participants
        .map(
            (participant) =>
                participant.label ?? t("workspaceNav.calendarPage.event.memberFallback"),
        )
        .join(" · ");
}

function eventPeek(event: CalendarEventRow): EntityPeekProjection {
    return {
        kind: "calendar",
        id: event.id,
        workspaceId: event.workspaceId,
        title: event.title,
        subtitle: sourceLabel(event),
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
                wireEntityRef({
                    type: ref.type,
                    id: ref.id,
                    workspaceId: event.workspaceId,
                }),
            )
            .filter((ref): ref is NonNullable<typeof ref> => ref !== null),
    };
}
</script>

<template>
    <section
        class="min-w-0 rounded-lg border border-border bg-card p-3 text-left shadow-sm"
        data-testid="calendar-day-peek"
        :data-day-key="dayKey"
    >
        <div class="flex flex-wrap items-baseline justify-between gap-2">
            <h2 class="text-sm font-semibold" data-testid="calendar-day-peek-title">
                {{ dayLabel }}
            </h2>
            <span class="text-xs text-muted-foreground">{{ dayEvents.length }}</span>
        </div>

        <p
            v-if="dayEvents.length === 0"
            class="mt-2 text-xs text-muted-foreground"
            data-testid="calendar-day-peek-empty"
        >
            {{ t("workspaceNav.calendarPage.month.emptyTitle") }}
        </p>

        <ul v-else class="mt-2 grid gap-1.5">
            <li v-for="event in dayEvents" :key="event.id">
                <EntityPeekPopover
                    :ref-value="{ kind: 'calendar', id: event.id, workspaceId: event.workspaceId }"
                    :projection="eventPeek(event)"
                >
                    <button
                        type="button"
                        class="flex w-full min-w-0 items-start gap-1.5 rounded-md border px-2 py-1.5 text-left text-xs transition-colors focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                        :class="
                            focusedEventId === event.id
                                ? 'border-selected-indicator bg-selected-bg text-selected-fg'
                                : 'border-border/70 hover:bg-muted/40'
                        "
                        :data-testid="`calendar-day-peek-event-${event.id}`"
                        :aria-label="`${event.title} · ${eventClockLabel(event)}`"
                        @click="emit('open', event.id)"
                    >
                        <component
                            :is="sourceIcon(event)"
                            class="mt-0.5 size-3.5 shrink-0 text-muted-foreground"
                            aria-hidden="true"
                        />
                        <span class="min-w-0 flex-1">
                            <span class="flex min-w-0 flex-wrap items-center gap-1">
                                <span class="min-w-0 truncate font-medium">{{ event.title }}</span>
                                <span class="shrink-0 text-muted-foreground">
                                    {{ t(STATUS_LABEL_KEYS[event.status]) }}
                                </span>
                                <span
                                    v-if="sourceLabel(event)"
                                    class="shrink-0 text-muted-foreground"
                                >
                                    · {{ sourceLabel(event) }}
                                </span>
                            </span>
                            <span
                                class="mt-0.5 flex min-w-0 items-center gap-1 text-muted-foreground"
                            >
                                <CalendarClock class="size-3 shrink-0" aria-hidden="true" />
                                <span class="truncate">
                                    {{ eventClockLabel(event) }} · {{ event.timezone }}
                                </span>
                            </span>
                            <span
                                v-if="
                                    event.participants.length > 0 || event.visibility === 'private'
                                "
                                class="mt-0.5 block truncate text-muted-foreground"
                            >
                                {{ participantNames(event) }}
                                <template v-if="event.visibility === 'private'">
                                    · {{ t("workspaceNav.calendarPage.event.private") }}
                                </template>
                            </span>
                        </span>
                        <ChevronRight class="mt-0.5 size-3.5 shrink-0 text-muted-foreground" />
                    </button>
                </EntityPeekPopover>
            </li>
        </ul>
    </section>
</template>
