<script setup lang="ts">
import { computed, ref } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { validateField } from "../../../lib/formValidation";
import { CalendarClock, Check, Clock3, Link2, X } from "@lucide/vue";
import { Button } from "../../../components/ui/button";
import EntityPeekTrigger from "../../../components/EntityPeekTrigger.vue";
import { formatDateTime } from "../../../lib/dateFormat";
import { wireEntityRef } from "../../../lib/entityRoutes";
import { sourceIcon } from "./calendarIdentity";
import {
    ACTUAL_SOURCE_LABEL_KEYS,
    AVAILABILITY_LABEL_KEYS,
    DISTURBANCE_LABEL_KEYS,
    QUESTION_POLICY_LABEL_KEYS,
    STATUS_LABEL_KEYS,
    type CalendarEventRow,
} from "./calendarTypes";

const t = useT();
const runtimeT = useRuntimeT();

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

const rescheduleOpen = ref(false);
const confirmCancel = ref(false);
const rescheduleError = ref("");
const start = ref(toInputValue(new Date(props.event.startsAt)));
const end = ref(toInputValue(new Date(props.event.endsAt)));
// 日期时间输入只接「必填」语义：`text.required.short` 只判非空（值形如 2026-12-14T09:00，< 64 字符）；
// 改期区间的先后（start < end）没有跨字段规则，仍由 `submitReschedule()` 既有的 timeOrder 检查兜住。
const tried = ref(false);
const startValidation = computed(() =>
    validateField("text.required.short", start.value, { touched: tried.value }),
);
const endValidation = computed(() =>
    validateField("text.required.short", end.value, { touched: tried.value }),
);
const rescheduleSubmitDisabled = computed(
    () => startValidation.value.submitDisabled || endValidation.value.submitDisabled,
);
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
const actualSource = computed(() =>
    props.event.actualSource
        ? runtimeT(ACTUAL_SOURCE_LABEL_KEYS[props.event.actualSource])
        : t("workspaceNav.calendarPage.event.actualNotHuman"),
);
const refLinks = computed(() =>
    props.event.refs.map((refItem) => ({
        raw: refItem,
        entity: wireEntityRef({
            type: refItem.type,
            id: refItem.id,
            workspaceId: props.event.workspaceId,
        }),
    })),
);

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
    tried.value = true;
    if (rescheduleSubmitDisabled.value) return;
    const startsAt = toIso(start.value);
    const endsAt = toIso(end.value);
    if (!startsAt || !endsAt || new Date(startsAt).getTime() >= new Date(endsAt).getTime()) {
        rescheduleError.value = t("workspaceNav.calendarPage.form.timeOrder");
        return;
    }
    emit("reschedule", startsAt, endsAt, timezone.value);
    rescheduleOpen.value = false;
}

function participantLabel(type: string, id: string, label: string | null): string {
    if (label && label !== "owner") return label;
    const fallback =
        type === "agent" ? "Agent" : t("workspaceNav.calendarPage.event.memberFallback");
    return `${fallback} ${id.slice(0, 8)}`;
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
                    <h2 class="min-w-0 break-words text-sm font-semibold">{{ event.title }}</h2>
                    <span
                        class="rounded border border-border bg-muted px-1.5 py-0.5 text-[11px] text-muted-foreground"
                    >
                        {{ runtimeT(STATUS_LABEL_KEYS[event.status]) }}
                    </span>
                    <span
                        v-if="event.creatorType === 'agent'"
                        class="rounded border border-border px-1.5 py-0.5 text-[11px] text-muted-foreground"
                    >
                        {{ t("workspaceNav.calendarPage.event.agentProposed") }}
                    </span>
                    <span
                        v-if="event.view === 'actual'"
                        class="rounded border border-border bg-muted px-1.5 py-0.5 text-[11px]"
                    >
                        <span aria-hidden="true">{{ sourceIcon(event.actualSource ?? null) }}</span>
                        <span data-testid="calendar-actual-source">{{ actualSource }}</span>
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
                    {{ t("workspaceNav.calendarPage.event.reschedule") }}
                </Button>
                <Button
                    v-if="!confirmCancel"
                    size="sm"
                    variant="ghost"
                    @click="confirmCancel = true"
                >
                    {{ t("workspaceNav.calendarPage.event.cancel") }}
                </Button>
                <Button v-else size="sm" variant="destructive" @click="emit('cancel')">
                    {{ t("workspaceNav.calendarPage.event.confirmCancel") }}
                </Button>
            </div>
        </div>

        <div class="flex flex-wrap gap-1.5 text-[11px] text-muted-foreground">
            <span class="rounded bg-muted px-1.5 py-0.5">
                {{ runtimeT(AVAILABILITY_LABEL_KEYS[event.availability]) }}
            </span>
            <span class="rounded bg-muted px-1.5 py-0.5">
                {{ runtimeT(DISTURBANCE_LABEL_KEYS[event.disturbance]) }}
            </span>
            <span class="rounded bg-muted px-1.5 py-0.5">
                {{ runtimeT(QUESTION_POLICY_LABEL_KEYS[event.agentQuestionPolicy]) }}
            </span>
            <span class="rounded border border-border px-1.5 py-0.5">
                {{
                    event.visibility === "private"
                        ? t("workspaceNav.calendarPage.event.private")
                        : t("workspaceNav.calendarPage.event.workspace")
                }}
            </span>
            <span
                v-if="event.preparationEnabled"
                class="rounded border border-border px-1.5 py-0.5"
            >
                {{ t("workspaceNav.calendarPage.event.preparation") }}
            </span>
            <span v-if="event.scheduledTaskId" class="rounded bg-muted px-1.5 py-0.5">
                {{ t("workspaceNav.calendarPage.event.scheduledTask") }}
                {{ event.scheduledTaskId.slice(0, 8) }}
            </span>
            <span v-if="event.linkedRunId" class="rounded bg-muted px-1.5 py-0.5">
                <Link2 class="mr-0.5 inline size-3" aria-hidden="true" />
                {{ t("workspaceNav.calendarPage.event.linkedRun") }}
                {{ event.linkedRunId.slice(0, 8) }}
            </span>
        </div>

        <p v-if="event.description" class="whitespace-pre-wrap text-sm">
            {{ event.description }}
        </p>
        <div v-if="event.view === 'actual'" class="rounded-md bg-muted/40 p-2">
            <p class="text-[11px] font-medium text-muted-foreground">
                {{ t("workspaceNav.calendarPage.event.conclusion") }}
            </p>
            <p v-if="event.conclusion" class="mt-0.5 whitespace-pre-wrap text-sm">
                {{ event.conclusion }}
            </p>
            <p v-else class="mt-0.5 text-sm text-muted-foreground">
                {{ t("workspaceNav.calendarPage.event.noConclusion") }}
            </p>
        </div>
        <div class="grid gap-2 text-xs sm:grid-cols-2">
            <div>
                <p class="text-[11px] text-muted-foreground">
                    {{ t("workspaceNav.calendarPage.event.participants") }}
                </p>
                <p v-if="event.participants.length === 0" class="mt-0.5">
                    {{ t("workspaceNav.calendarPage.event.noParticipants") }}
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
                <p class="text-[11px] text-muted-foreground">
                    {{ t("workspaceNav.calendarPage.event.refs") }}
                </p>
                <p class="mt-0.5 flex flex-wrap gap-1">
                    <template v-for="ref in refLinks" :key="`${ref.raw.type}:${ref.raw.id}`">
                        <EntityPeekTrigger
                            v-if="ref.entity"
                            :ref-value="ref.entity"
                            class="rounded bg-muted px-1.5 py-0.5"
                        >
                            {{ ref.raw.type }}:{{ ref.raw.id.slice(0, 8) }}
                        </EntityPeekTrigger>
                        <span v-else class="rounded bg-muted px-1.5 py-0.5">
                            {{ ref.raw.type }}:{{ ref.raw.id.slice(0, 8) }}
                        </span>
                    </template>
                </p>
            </div>
        </div>

        <div v-if="canRespond" class="flex flex-wrap gap-1.5">
            <Button size="sm" :disabled="busy" @click="emit('accept')">
                <Check class="size-3.5" aria-hidden="true" />
                {{ t("workspaceNav.calendarPage.event.accept") }}
            </Button>
            <Button size="sm" variant="outline" :disabled="busy" @click="emit('decline')">
                <X class="size-3.5" aria-hidden="true" />
                {{ t("workspaceNav.calendarPage.event.decline") }}
            </Button>
        </div>

        <div
            v-if="rescheduleOpen"
            class="grid gap-2 rounded-md border border-border bg-muted/20 p-2 sm:grid-cols-2"
        >
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.event.rescheduleStart") }}</span>
                <input
                    v-model="start"
                    type="datetime-local"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    data-form-field="text.required.short"
                />
                <p v-if="startValidation.showError" class="text-xs text-destructive">
                    {{ t(startValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.event.rescheduleEnd") }}</span>
                <input
                    v-model="end"
                    type="datetime-local"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    data-form-field="text.required.short"
                />
                <p v-if="endValidation.showError" class="text-xs text-destructive">
                    {{ t(endValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <p v-if="rescheduleError" class="text-xs text-destructive sm:col-span-2" role="alert">
                {{ rescheduleError }}
            </p>
            <div class="flex justify-end gap-2 sm:col-span-2">
                <Button size="sm" variant="ghost" @click="rescheduleOpen = false">
                    {{ t("workspaceNav.calendarPage.form.cancel") }}
                </Button>
                <Button
                    size="sm"
                    :disabled="busy || rescheduleSubmitDisabled"
                    @click="submitReschedule"
                >
                    {{ t("workspaceNav.calendarPage.event.saveReschedule") }}
                </Button>
            </div>
        </div>
    </article>
</template>
