<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { validateField } from "../../../lib/formValidation";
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
/** 提交过至少一次才显示必填红字；值非法则即时禁用保存。 */
const tried = ref(false);
const titleValidation = computed(() =>
    validateField("text.required.medium", form.value.title, { touched: tried.value }),
);
// 日期时间输入只接「必填」语义：通用族里不带长度/格式判据的只有 `text.required.short`
// （值形如 2026-12-14T09:00，16 字符 < 64）。区间先后（startsAt < endsAt）没有跨字段规则，
// 仍由 `submit()` 里既有的 timeOrder 检查兜住。
const startsAtValidation = computed(() =>
    validateField("text.required.short", form.value.startsAt, { touched: tried.value }),
);
const endsAtValidation = computed(() =>
    validateField("text.required.short", form.value.endsAt, { touched: tried.value }),
);
const availabilityValidation = computed(() =>
    validateField("select.required", form.value.availability, { touched: tried.value }),
);
const disturbanceValidation = computed(() =>
    validateField("select.required", form.value.disturbance, { touched: tried.value }),
);
const questionPolicyValidation = computed(() =>
    validateField("select.required", form.value.agentQuestionPolicy, { touched: tried.value }),
);
const visibilityValidation = computed(() =>
    validateField("select.required", form.value.visibility, { touched: tried.value }),
);
// occurrenceKey 的既有上限 200（maxlength）与 text.optional.medium 同档；两个 UUID 输入按同一档兜住。
const occurrenceKeyValidation = computed(() =>
    validateField("text.optional.medium", form.value.occurrenceKey, { touched: tried.value }),
);
const scheduledTaskValidation = computed(() =>
    validateField("text.optional.medium", form.value.scheduledTaskId, { touched: tried.value }),
);
const linkedRunValidation = computed(() =>
    validateField("text.optional.medium", form.value.linkedRunId, { touched: tried.value }),
);
// 三个多行文本域走多行族（`textarea.*` 只拦换行/制表之外的控制字符，长度按码点）：
// description/conclusion 与后端 20 000 上限对齐；participants/refs 的行内语义仍由
// 既有 `parseParticipants` / `parseRefs` 校验，这里只管长度与控制字符。
const descriptionValidation = computed(() =>
    validateField("textarea.optional.20000", form.value.description, { touched: tried.value }),
);
const participantsValidation = computed(() =>
    validateField("textarea.optional.20000", form.value.participants, { touched: tried.value }),
);
const refsValidation = computed(() =>
    validateField("textarea.optional.20000", form.value.refs, { touched: tried.value }),
);
const conclusionValidation = computed(() =>
    validateField("textarea.optional.20000", form.value.conclusion, { touched: tried.value }),
);
// 布尔族只吃字符串：`validateField` 对 `false` 会折成空串，故显式 `String(...)` 取 "true"/"false"。
const preparationValidation = computed(() =>
    validateField("boolean.required", String(form.value.preparationEnabled), {
        touched: tried.value,
    }),
);
const formSubmitDisabled = computed(
    () =>
        titleValidation.value.submitDisabled ||
        startsAtValidation.value.submitDisabled ||
        endsAtValidation.value.submitDisabled ||
        availabilityValidation.value.submitDisabled ||
        disturbanceValidation.value.submitDisabled ||
        questionPolicyValidation.value.submitDisabled ||
        visibilityValidation.value.submitDisabled ||
        occurrenceKeyValidation.value.submitDisabled ||
        scheduledTaskValidation.value.submitDisabled ||
        linkedRunValidation.value.submitDisabled ||
        descriptionValidation.value.submitDisabled ||
        participantsValidation.value.submitDisabled ||
        refsValidation.value.submitDisabled ||
        conclusionValidation.value.submitDisabled ||
        preparationValidation.value.submitDisabled,
);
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
    tried.value = true;
    if (formSubmitDisabled.value) return;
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
                    data-form-field="text.required.medium"
                />
                <p v-if="titleValidation.showError" class="text-xs text-destructive">
                    {{ t(titleValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label class="flex flex-col gap-1 text-xs md:col-span-2">
                <span>{{ t("workspaceNav.calendarPage.form.description") }}</span>
                <textarea
                    v-model="form.description"
                    maxlength="20000"
                    :aria-label="t('workspaceNav.calendarPage.form.description')"
                    class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 text-sm"
                    data-form-field="textarea.optional.20000"
                />
                <p v-if="descriptionValidation.showError" class="text-xs text-destructive">
                    {{ t(descriptionValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.startsAt") }}</span>
                <input
                    v-model="form.startsAt"
                    type="datetime-local"
                    :aria-label="t('workspaceNav.calendarPage.form.startsAt')"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    data-testid="calendar-form-start"
                    data-form-field="text.required.short"
                />
                <p v-if="startsAtValidation.showError" class="text-xs text-destructive">
                    {{ t(startsAtValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.endsAt") }}</span>
                <input
                    v-model="form.endsAt"
                    type="datetime-local"
                    :aria-label="t('workspaceNav.calendarPage.form.endsAt')"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    data-testid="calendar-form-end"
                    data-form-field="text.required.short"
                />
                <p v-if="endsAtValidation.showError" class="text-xs text-destructive">
                    {{ t(endsAtValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.availability") }}</span>
                <select
                    v-model="form.availability"
                    :aria-label="t('workspaceNav.calendarPage.form.availability')"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    data-form-field="select.required"
                >
                    <option v-for="value in AVAILABILITY_OPTIONS" :key="value" :value="value">
                        {{ runtimeT(AVAILABILITY_LABEL_KEYS[value]) }}
                    </option>
                </select>
                <p v-if="availabilityValidation.showError" class="text-xs text-destructive">
                    {{ t(availabilityValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.disturbance") }}</span>
                <select
                    v-model="form.disturbance"
                    :aria-label="t('workspaceNav.calendarPage.form.disturbance')"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    data-form-field="select.required"
                >
                    <option v-for="value in DISTURBANCE_OPTIONS" :key="value" :value="value">
                        {{ runtimeT(DISTURBANCE_LABEL_KEYS[value]) }}
                    </option>
                </select>
                <p v-if="disturbanceValidation.showError" class="text-xs text-destructive">
                    {{ t(disturbanceValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.agentQuestions") }}</span>
                <select
                    v-model="form.agentQuestionPolicy"
                    :aria-label="t('workspaceNav.calendarPage.form.agentQuestions')"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    data-form-field="select.required"
                >
                    <option v-for="value in QUESTION_OPTIONS" :key="value" :value="value">
                        {{ runtimeT(QUESTION_POLICY_LABEL_KEYS[value]) }}
                    </option>
                </select>
                <p v-if="questionPolicyValidation.showError" class="text-xs text-destructive">
                    {{ t(questionPolicyValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.visibility") }}</span>
                <select
                    v-model="form.visibility"
                    :aria-label="t('workspaceNav.calendarPage.form.visibility')"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    data-form-field="select.required"
                >
                    <option value="private">
                        {{ t("workspaceNav.calendarPage.form.private") }}
                    </option>
                    <option value="workspace" :disabled="!workspaceScoped">
                        {{ t("workspaceNav.calendarPage.form.workspace") }}
                    </option>
                </select>
                <p v-if="visibilityValidation.showError" class="text-xs text-destructive">
                    {{ t(visibilityValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.occurrence") }}</span>
                <input
                    v-model="form.occurrenceKey"
                    maxlength="200"
                    :aria-label="t('workspaceNav.calendarPage.form.occurrence')"
                    class="h-8 rounded-md border border-border bg-background px-2 font-mono text-xs"
                    data-form-field="text.optional.medium"
                />
                <p v-if="occurrenceKeyValidation.showError" class="text-xs text-destructive">
                    {{ t(occurrenceKeyValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.scheduledTask") }}</span>
                <input
                    v-model="form.scheduledTaskId"
                    :aria-label="t('workspaceNav.calendarPage.form.scheduledTask')"
                    class="h-8 rounded-md border border-border bg-background px-2 font-mono text-xs"
                    data-form-field="text.optional.medium"
                />
                <p v-if="scheduledTaskValidation.showError" class="text-xs text-destructive">
                    {{ t(scheduledTaskValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label v-if="isActual" class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.linkedRun") }}</span>
                <input
                    v-model="form.linkedRunId"
                    :aria-label="t('workspaceNav.calendarPage.form.linkedRun')"
                    class="h-8 rounded-md border border-border bg-background px-2 font-mono text-xs"
                    data-form-field="text.optional.medium"
                />
                <p v-if="linkedRunValidation.showError" class="text-xs text-destructive">
                    {{ t(linkedRunValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.participants") }}</span>
                <textarea
                    v-model="form.participants"
                    :aria-label="t('workspaceNav.calendarPage.form.participants')"
                    class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 font-mono text-xs"
                    data-form-field="textarea.optional.20000"
                />
                <p v-if="participantsValidation.showError" class="text-xs text-destructive">
                    {{ t(participantsValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ t("workspaceNav.calendarPage.form.refs") }}</span>
                <textarea
                    v-model="form.refs"
                    :aria-label="t('workspaceNav.calendarPage.form.refs')"
                    class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 font-mono text-xs"
                    data-form-field="textarea.optional.20000"
                />
                <p v-if="refsValidation.showError" class="text-xs text-destructive">
                    {{ t(refsValidation.primaryIssue!.messageKey) }}
                </p>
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
                    data-form-field="textarea.optional.20000"
                />
                <p v-if="conclusionValidation.showError" class="text-xs text-destructive">
                    {{ t(conclusionValidation.primaryIssue!.messageKey) }}
                </p>
            </label>
        </div>
        <label v-if="!isActual" class="flex items-center gap-2 text-xs">
            <input
                v-model="form.preparationEnabled"
                type="checkbox"
                :aria-label="t('workspaceNav.calendarPage.form.preparation')"
                data-form-field="boolean.required"
            />
            <span>{{ t("workspaceNav.calendarPage.form.preparation") }}</span>
            <p v-if="preparationValidation.showError" class="text-xs text-destructive">
                {{ t(preparationValidation.primaryIssue!.messageKey) }}
            </p>
        </label>
        <p v-if="formError || errorText" class="text-xs text-destructive" role="alert">
            {{ formError || errorText }}
        </p>
        <div class="flex justify-end gap-2">
            <Button type="button" variant="ghost" size="sm" @click="emit('cancel')">
                {{ t("workspaceNav.calendarPage.form.cancel") }}
            </Button>
            <Button type="submit" size="sm" :disabled="submitting || formSubmitDisabled">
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
