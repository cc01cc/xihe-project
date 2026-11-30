<script setup lang="ts">
import { computed, ref } from "vue";
import { CalendarClock, Check, Clock3, Link2, X } from "@lucide/vue";
import { Button } from "../../../components/ui/button";
import { formatDateTime } from "../../../lib/dateFormat";
import {
    AVAILABILITY_LABELS,
    DISTURBANCE_LABELS,
    QUESTION_POLICY_LABELS,
    STATUS_LABELS,
    type CalendarEventRow,
} from "./calendarTypes";

const props = defineProps<{
    event: CalendarEventRow;
    busy: boolean;
}>();
const emit = defineEmits<{
    accept: [];
    decline: [];
    cancel: [];
    reschedule: [startsAt: string, endsAt: string, timezone: string];
}>();

const copy = {
    accept: "接受",
    decline: "拒绝",
    reschedule: "改期",
    cancel: "取消日程",
    confirmCancel: "确认取消",
    saveReschedule: "保存新时间",
    rescheduleStart: "新开始",
    rescheduleEnd: "新结束",
    actualConfirmed: "本人确认",
    actualNotHuman: "非人类确认",
    private: "私有",
    workspace: "工作区可见",
    preparation: "会前准备已开启",
    agentProposed: "Agent 提议",
    linkedRun: "关联 run",
    scheduledTask: "自动化任务",
    conclusion: "实际结论",
    participants: "参与者",
    refs: "引用",
    noParticipants: "未登记参与者",
    timeOrder: "结束时间必须晚于开始时间",
};

const rescheduleOpen = ref(false);
const confirmCancel = ref(false);
const rescheduleError = ref("");
const start = ref(toInputValue(new Date(props.event.startsAt)));
const end = ref(toInputValue(new Date(props.event.endsAt)));
const timezone = computed(
    () => new Intl.DateTimeFormat().resolvedOptions().timeZone || props.event.timezone || "UTC",
);
const canRespond = computed(
    () => props.event.view === "schedule" && props.event.status === "proposed",
);
const canReschedule = computed(
    () =>
        props.event.view === "schedule" &&
        (props.event.status === "proposed" || props.event.status === "accepted"),
);
const actualSource = computed(() => {
    if (props.event.actualSource === "human_confirmed") return copy.actualConfirmed;
    return copy.actualNotHuman;
});

function toInputValue(date: Date): string {
    const pad = (value: number) => String(value).padStart(2, "0");
    return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

function toIso(value: string): string | null {
    const parsed = new Date(value);
    return Number.isNaN(parsed.getTime()) ? null : parsed.toISOString();
}

function submitReschedule(): void {
    rescheduleError.value = "";
    const startsAt = toIso(start.value);
    const endsAt = toIso(end.value);
    if (!startsAt || !endsAt || new Date(startsAt).getTime() >= new Date(endsAt).getTime()) {
        rescheduleError.value = copy.timeOrder;
        return;
    }
    emit("reschedule", startsAt, endsAt, timezone.value);
    rescheduleOpen.value = false;
}

function participantLabel(type: string, id: string, label: string | null): string {
    if (label && label !== "owner") return label;
    return `${type === "agent" ? "Agent" : "成员"} ${id.slice(0, 8)}`;
}
</script>

<template>
    <article
        class="flex flex-col gap-2 rounded-lg border border-border bg-card p-3"
        :data-testid="`calendar-event-${event.id}`"
    >
        <div class="flex flex-wrap items-start gap-2">
            <div class="min-w-0 flex-1">
                <div class="flex flex-wrap items-center gap-1.5">
                    <h2 class="min-w-0 truncate text-sm font-semibold">{{ event.title }}</h2>
                    <span
                        class="rounded border border-border bg-muted px-1.5 py-0.5 text-[11px] text-muted-foreground"
                    >
                        {{ STATUS_LABELS[event.status] }}
                    </span>
                    <span
                        v-if="event.creatorType === 'agent'"
                        class="rounded border border-border px-1.5 py-0.5 text-[11px] text-muted-foreground"
                    >
                        {{ copy.agentProposed }}
                    </span>
                    <span
                        v-if="event.view === 'actual'"
                        class="rounded border border-border bg-muted px-1.5 py-0.5 text-[11px]"
                        data-testid="calendar-actual-source"
                    >
                        {{ actualSource }}
                    </span>
                </div>
                <p class="mt-1 flex items-center gap-1.5 text-xs text-muted-foreground">
                    <CalendarClock class="size-3.5" aria-hidden="true" />
                    {{ formatDateTime(event.startsAt, "—", { timeZone: event.timezone }) }}
                    <span aria-hidden="true">→</span>
                    {{ formatDateTime(event.endsAt, "—", { timeZone: event.timezone }) }}
                    <span>· {{ event.timezone }}</span>
                </p>
            </div>
            <div v-if="canReschedule" class="flex shrink-0 flex-wrap gap-1.5">
                <Button size="sm" variant="outline" @click="rescheduleOpen = !rescheduleOpen">
                    <Clock3 class="size-3.5" aria-hidden="true" />
                    {{ copy.reschedule }}
                </Button>
                <Button
                    v-if="!confirmCancel"
                    size="sm"
                    variant="ghost"
                    @click="confirmCancel = true"
                >
                    {{ copy.cancel }}
                </Button>
                <Button v-else size="sm" variant="destructive" @click="emit('cancel')">
                    {{ copy.confirmCancel }}
                </Button>
            </div>
        </div>

        <div class="flex flex-wrap gap-1.5 text-[11px] text-muted-foreground">
            <span class="rounded bg-muted px-1.5 py-0.5">
                {{ AVAILABILITY_LABELS[event.availability] }}
            </span>
            <span class="rounded bg-muted px-1.5 py-0.5">
                {{ DISTURBANCE_LABELS[event.disturbance] }}
            </span>
            <span class="rounded bg-muted px-1.5 py-0.5">
                {{ QUESTION_POLICY_LABELS[event.agentQuestionPolicy] }}
            </span>
            <span class="rounded border border-border px-1.5 py-0.5">
                {{ event.visibility === "private" ? copy.private : copy.workspace }}
            </span>
            <span
                v-if="event.preparationEnabled"
                class="rounded border border-border px-1.5 py-0.5"
            >
                {{ copy.preparation }}
            </span>
            <span v-if="event.scheduledTaskId" class="rounded bg-muted px-1.5 py-0.5">
                {{ copy.scheduledTask }} {{ event.scheduledTaskId.slice(0, 8) }}
            </span>
            <span v-if="event.linkedRunId" class="rounded bg-muted px-1.5 py-0.5">
                <Link2 class="mr-0.5 inline size-3" aria-hidden="true" />
                {{ copy.linkedRun }} {{ event.linkedRunId.slice(0, 8) }}
            </span>
        </div>

        <p v-if="event.description" class="whitespace-pre-wrap text-sm">
            {{ event.description }}
        </p>
        <div v-if="event.view === 'actual'" class="rounded-md bg-muted/40 p-2">
            <p class="text-[11px] font-medium text-muted-foreground">{{ copy.conclusion }}</p>
            <p class="mt-0.5 whitespace-pre-wrap text-sm">{{ event.conclusion }}</p>
        </div>
        <div class="grid gap-2 text-xs sm:grid-cols-2">
            <div>
                <p class="text-[11px] text-muted-foreground">{{ copy.participants }}</p>
                <p v-if="event.participants.length === 0" class="mt-0.5">
                    {{ copy.noParticipants }}
                </p>
                <p v-else class="mt-0.5 flex flex-wrap gap-1">
                    <span
                        v-for="participant in event.participants"
                        :key="`${participant.type}:${participant.id}`"
                        class="rounded bg-muted px-1.5 py-0.5"
                    >
                        {{ participantLabel(participant.type, participant.id, participant.label) }}
                    </span>
                </p>
            </div>
            <div v-if="event.refs.length > 0">
                <p class="text-[11px] text-muted-foreground">{{ copy.refs }}</p>
                <p class="mt-0.5 flex flex-wrap gap-1">
                    <span
                        v-for="ref in event.refs"
                        :key="`${ref.type}:${ref.id}`"
                        class="rounded bg-muted px-1.5 py-0.5"
                    >
                        {{ ref.type }}:{{ ref.id.slice(0, 8) }}
                    </span>
                </p>
            </div>
        </div>

        <div v-if="canRespond" class="flex flex-wrap gap-1.5">
            <Button size="sm" :disabled="busy" @click="emit('accept')">
                <Check class="size-3.5" aria-hidden="true" />
                {{ copy.accept }}
            </Button>
            <Button size="sm" variant="outline" :disabled="busy" @click="emit('decline')">
                <X class="size-3.5" aria-hidden="true" />
                {{ copy.decline }}
            </Button>
        </div>

        <div
            v-if="rescheduleOpen"
            class="grid gap-2 rounded-md border border-border bg-muted/20 p-2 sm:grid-cols-2"
        >
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ copy.rescheduleStart }}</span>
                <input
                    v-model="start"
                    type="datetime-local"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ copy.rescheduleEnd }}</span>
                <input
                    v-model="end"
                    type="datetime-local"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                />
            </label>
            <p v-if="rescheduleError" class="text-xs text-destructive sm:col-span-2" role="alert">
                {{ rescheduleError }}
            </p>
            <div class="flex justify-end gap-2 sm:col-span-2">
                <Button size="sm" variant="ghost" @click="rescheduleOpen = false">
                    {{ copy.cancel }}
                </Button>
                <Button size="sm" :disabled="busy" @click="submitReschedule">
                    {{ copy.saveReschedule }}
                </Button>
            </div>
        </div>
    </article>
</template>
