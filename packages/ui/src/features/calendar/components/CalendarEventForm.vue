<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { X } from "@lucide/vue";
import { Button } from "../../../components/ui/button";
import {
    AVAILABILITY_LABEL_KEYS,
    DISTURBANCE_LABEL_KEYS,
    QUESTION_POLICY_LABEL_KEYS,
    type CalendarAgentQuestionPolicy,
    type CalendarAvailability,
    type CalendarDisturbance,
    type CalendarEventInput,
    type CalendarParticipant,
    type CalendarRef,
    type CalendarViewKind,
    type CalendarVisibility,
} from "./calendarTypes";

const t = useT();
const runtimeT = useRuntimeT();

const props = defineProps<{
    view: CalendarViewKind;
    submitting: boolean;
    errorText: string;
    workspaceScoped: boolean;
}>();
const emit = defineEmits<{
    submit: [input: CalendarEventInput];
    cancel: [];
}>();

const localTimezone = new Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC";

const AVAILABILITY_OPTIONS: CalendarAvailability[] = ["free", "busy", "tentative"];
const DISTURBANCE_OPTIONS: CalendarDisturbance[] = ["silent", "async", "urgent", "live"];
const QUESTION_OPTIONS: CalendarAgentQuestionPolicy[] = ["allowed", "async_only", "blocked"];
function toInputValue(date: Date): string {
    const pad = (value: number) => String(value).padStart(2, "0");
    return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

function defaultTimes(view: CalendarViewKind): { startsAt: string; endsAt: string } {
    const start = new Date();
    if (view === "actual") {
        start.setMinutes(0, 0, 0);
        start.setHours(start.getHours() - 1);
    } else {
        start.setMinutes(0, 0, 0);
        start.setHours(start.getHours() + 1);
    }
    const end = new Date(start.getTime() + 60 * 60 * 1000);
    return { startsAt: toInputValue(start), endsAt: toInputValue(end) };
}

const initialTimes = defaultTimes(props.view);
const form = ref({
    title: "",
    description: "",
    startsAt: initialTimes.startsAt,
    endsAt: initialTimes.endsAt,
    availability: "busy" as CalendarAvailability,
    disturbance: "async" as CalendarDisturbance,
    agentQuestionPolicy: "allowed" as CalendarAgentQuestionPolicy,
    visibility: "private" as CalendarVisibility,
    participants: "",
    refs: "",
    occurrenceKey: "",
    scheduledTaskId: "",
    linkedRunId: "",
    conclusion: "",
    preparationEnabled: false,
});
const formError = ref("");
const isActual = computed(() => props.view === "actual");

function resetTimes(): void {
    const times = defaultTimes(props.view);
    form.value.startsAt = times.startsAt;
    form.value.endsAt = times.endsAt;
}

watch(
    () => props.view,
    () => {
        formError.value = "";
        form.value.preparationEnabled = false;
        resetTimes();
    },
);

function parseParticipants(value: string): CalendarParticipant[] | null {
    const rows: CalendarParticipant[] = [];
    for (const raw of value.split(/\r?\n/)) {
        const line = raw.trim();
        if (!line) continue;
        const separator = line.indexOf(":");
        if (separator <= 0) return null;
        const type = line.slice(0, separator).trim();
        const id = line.slice(separator + 1).trim();
        if ((type !== "human" && type !== "agent") || !id) return null;
        rows.push({ type, id, label: null });
    }
    return rows;
}

function parseRefs(value: string): CalendarRef[] | null {
    const rows: CalendarRef[] = [];
    for (const raw of value.split(/\r?\n/)) {
        const line = raw.trim();
        if (!line) continue;
        const separator = line.indexOf(":");
        if (separator <= 0) return null;
        const type = line.slice(0, separator).trim();
        const id = line.slice(separator + 1).trim();
        if (!type || !id) return null;
        rows.push({ type, id });
    }
    return rows;
}

function toIso(value: string): string | null {
    if (!value) return null;
    const parsed = new Date(value);
    return Number.isNaN(parsed.getTime()) ? null : parsed.toISOString();
}

function submit(): void {
    formError.value = "";
    const startsAt = toIso(form.value.startsAt);
    const endsAt = toIso(form.value.endsAt);
    if (!form.value.title.trim() || !startsAt || !endsAt) {
        formError.value = t("workspaceNav.calendarPage.form.required");
        return;
    }
    if (new Date(startsAt).getTime() >= new Date(endsAt).getTime()) {
        formError.value = t("workspaceNav.calendarPage.form.timeOrder");
        return;
    }
    const participants = parseParticipants(form.value.participants);
    if (!participants) {
        formError.value = t("workspaceNav.calendarPage.form.invalidParticipants");
        return;
    }
    const refs = parseRefs(form.value.refs);
    if (!refs) {
        formError.value = t("workspaceNav.calendarPage.form.invalidRefs");
        return;
    }
    emit("submit", {
        view: props.view,
        title: form.value.title.trim(),
        description: form.value.description.trim() || null,
        startsAt,
        endsAt,
        timezone: localTimezone,
        availability: form.value.availability,
        disturbance: form.value.disturbance,
        agentQuestionPolicy: form.value.agentQuestionPolicy,
        visibility: form.value.visibility,
        occurrenceKey: form.value.occurrenceKey.trim() || null,
        scheduledTaskId: form.value.scheduledTaskId.trim() || null,
        linkedRunId: isActual.value ? form.value.linkedRunId.trim() || null : null,
        participants,
        refs,
        conclusion: isActual.value ? form.value.conclusion.trim() || null : null,
        preparationEnabled: isActual.value ? false : form.value.preparationEnabled,
    });
}
</script>

<template>
    <form
        class="flex flex-col gap-3 rounded-lg border border-border bg-card p-4"
        data-testid="calendar-event-form"
        @submit.prevent="submit"
    >
        <div class="flex items-start justify-between gap-2">
            <div>
                <h2 class="text-sm font-semibold">
                    {{
                        isActual
                            ? t("workspaceNav.calendarPage.form.actualTitle")
                            : t("workspaceNav.calendarPage.form.scheduleTitle")
                    }}
                </h2>
                <p v-if="isActual" class="mt-1 max-w-3xl text-xs text-muted-foreground">
                    {{ t("workspaceNav.calendarPage.form.actualHint") }}
                </p>
            </div>
            <Button type="button" variant="ghost" size="sm" @click="emit('cancel')">
                <X class="size-3.5" aria-hidden="true" />
                {{ t("workspaceNav.calendarPage.form.cancel") }}
            </Button>
        </div>

        <div class="grid gap-3 md:grid-cols-2">
            <label class="flex flex-col gap-1 text-xs md:col-span-2">
                <span>{{ t("workspaceNav.calendarPage.form.title") }}</span>
                <input
                    v-model="form.title"
                    maxlength="200"
                    :aria-label="t('workspaceNav.calendarPage.form.title')"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    data-testid="calendar-form-title"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs md:col-span-2">
                <span>{{ t("workspaceNav.calendarPage.form.description") }}</span>
                <textarea
                    v-model="form.description"
                    maxlength="20000"
                    :aria-label="t('workspaceNav.calendarPage.form.description')"
                    class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 text-sm"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.startsAt") }}</span>
                <input
                    v-model="form.startsAt"
                    type="datetime-local"
                    :aria-label="t('workspaceNav.calendarPage.form.startsAt')"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    data-testid="calendar-form-start"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.endsAt") }}</span>
                <input
                    v-model="form.endsAt"
                    type="datetime-local"
                    :aria-label="t('workspaceNav.calendarPage.form.endsAt')"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    data-testid="calendar-form-end"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.availability") }}</span>
                <select
                    v-model="form.availability"
                    :aria-label="t('workspaceNav.calendarPage.form.availability')"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                >
                    <option v-for="value in AVAILABILITY_OPTIONS" :key="value" :value="value">
                        {{ runtimeT(AVAILABILITY_LABEL_KEYS[value]) }}
                    </option>
                </select>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.disturbance") }}</span>
                <select
                    v-model="form.disturbance"
                    :aria-label="t('workspaceNav.calendarPage.form.disturbance')"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                >
                    <option v-for="value in DISTURBANCE_OPTIONS" :key="value" :value="value">
                        {{ runtimeT(DISTURBANCE_LABEL_KEYS[value]) }}
                    </option>
                </select>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.agentQuestions") }}</span>
                <select
                    v-model="form.agentQuestionPolicy"
                    :aria-label="t('workspaceNav.calendarPage.form.agentQuestions')"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                >
                    <option v-for="value in QUESTION_OPTIONS" :key="value" :value="value">
                        {{ runtimeT(QUESTION_POLICY_LABEL_KEYS[value]) }}
                    </option>
                </select>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.visibility") }}</span>
                <select
                    v-model="form.visibility"
                    :aria-label="t('workspaceNav.calendarPage.form.visibility')"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                >
                    <option value="private">
                        {{ t("workspaceNav.calendarPage.form.private") }}
                    </option>
                    <option value="workspace" :disabled="!workspaceScoped">
                        {{ t("workspaceNav.calendarPage.form.workspace") }}
                    </option>
                </select>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.occurrence") }}</span>
                <input
                    v-model="form.occurrenceKey"
                    maxlength="200"
                    :aria-label="t('workspaceNav.calendarPage.form.occurrence')"
                    class="h-8 rounded-md border border-border bg-background px-2 font-mono text-xs"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.scheduledTask") }}</span>
                <input
                    v-model="form.scheduledTaskId"
                    :aria-label="t('workspaceNav.calendarPage.form.scheduledTask')"
                    class="h-8 rounded-md border border-border bg-background px-2 font-mono text-xs"
                />
            </label>
            <label v-if="isActual" class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.linkedRun") }}</span>
                <input
                    v-model="form.linkedRunId"
                    :aria-label="t('workspaceNav.calendarPage.form.linkedRun')"
                    class="h-8 rounded-md border border-border bg-background px-2 font-mono text-xs"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.participants") }}</span>
                <textarea
                    v-model="form.participants"
                    :aria-label="t('workspaceNav.calendarPage.form.participants')"
                    class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 font-mono text-xs"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.refs") }}</span>
                <textarea
                    v-model="form.refs"
                    :aria-label="t('workspaceNav.calendarPage.form.refs')"
                    class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 font-mono text-xs"
                />
            </label>
            <label v-if="isActual" class="flex flex-col gap-1 text-xs md:col-span-2">
                <span>{{ t("workspaceNav.calendarPage.form.conclusion") }}</span>
                <span
                    class="text-[11px] text-muted-foreground"
                    data-testid="calendar-form-conclusion-hint"
                >
                    {{ t("workspaceNav.calendarPage.form.conclusionHint") }}
                </span>
                <textarea
                    v-model="form.conclusion"
                    maxlength="20000"
                    :aria-label="t('workspaceNav.calendarPage.form.conclusion')"
                    class="min-h-20 rounded-md border border-border bg-background px-2 py-1.5 text-sm"
                    data-testid="calendar-form-conclusion"
                />
            </label>
        </div>

        <label v-if="!isActual" class="flex items-center gap-2 text-xs">
            <input
                v-model="form.preparationEnabled"
                type="checkbox"
                :aria-label="t('workspaceNav.calendarPage.form.preparation')"
            />
            <span>{{ t("workspaceNav.calendarPage.form.preparation") }}</span>
        </label>
        <p v-if="formError || errorText" class="text-xs text-destructive" role="alert">
            {{ formError || errorText }}
        </p>
        <div class="flex justify-end gap-2">
            <Button type="button" variant="ghost" size="sm" @click="emit('cancel')">
                {{ t("workspaceNav.calendarPage.form.cancel") }}
            </Button>
            <Button type="submit" size="sm" :disabled="submitting">
                {{
                    submitting
                        ? t("workspaceNav.calendarPage.form.saving")
                        : isActual
                          ? t("workspaceNav.calendarPage.form.saveActual")
                          : t("workspaceNav.calendarPage.form.saveSchedule")
                }}
            </Button>
        </div>
    </form>
</template>
