<script setup lang="ts">
import CalendarEventCard from "./CalendarEventCard.vue";
import type { CalendarEventRow } from "./calendarTypes";

defineProps<{
    events: CalendarEventRow[];
    highlightedId?: string;
    busyId?: string;
    testId: string;
}>();
const emit = defineEmits<{
    accept: [event: CalendarEventRow];
    decline: [event: CalendarEventRow];
    cancel: [event: CalendarEventRow];
    reschedule: [
        event: CalendarEventRow,
        values: { startsAt: string; endsAt: string; timezone: string },
    ];
}>();
</script>

<template>
    <div class="flex flex-col gap-2" :data-testid="testId">
        <div
            v-for="event in events"
            :key="event.id"
            :class="highlightedId === event.id ? 'rounded-lg ring-2 ring-selected-indicator' : ''"
        >
            <CalendarEventCard
                :event="event"
                :busy="busyId === event.id"
                @accept="emit('accept', event)"
                @decline="emit('decline', event)"
                @cancel="emit('cancel', event)"
                @reschedule="
                    (startsAt, endsAt, timezone) =>
                        emit('reschedule', event, { startsAt, endsAt, timezone })
                "
            />
        </div>
    </div>
</template>
