<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { X } from "@lucide/vue";
import { Button } from "../../../components/ui/button";
import type {
    CalendarAgentQuestionPolicy,
    CalendarAvailability,
    CalendarDisturbance,
    CalendarEventInput,
    CalendarParticipant,
    CalendarRef,
    CalendarViewKind,
    CalendarVisibility,
} from "./calendarTypes";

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

const copy = {
    scheduleTitle: "安排一次日程",
    actualTitle: "确认实际活动",
    actualHint: "实际视图只记录本人确认的活动；系统不会从 run、文件或接受状态自动推断。",
    title: "标题",
    description: "说明",
    startsAt: "开始",
    endsAt: "结束",
    availability: "忙闲",
    disturbance: "打扰策略",
    agentQuestions: "Agent 提问",
    visibility: "可见性",
    private: "私有（团队只看忙闲）",
    workspace: "工作区可见",
    participants: "参与者（每行 human:<uuid> 或 agent:<uuid>）",
    refs: "关联引用（每行 type:id）",
    occurrenceKey: "occurrence key（可选，重复事件必填）",
    scheduledTask: "关联自动化任务 id（可选）",
    linkedRun: "关联 run id（可选）",
    conclusion: "实际结论",
    preparation: "开启会前准备（只登记偏好，不在此页创建触发器）",
    saveSchedule: "创建日程",
    saveActual: "确认实际活动",
    saving: "保存中…",
    cancel: "取消",
    required: "标题与起止时间必填",
    timeOrder: "结束时间必须晚于开始时间",
    actualRequired: "实际活动必须填写结论",
    invalidParticipants: "参与者格式应为 human:<uuid> 或 agent:<uuid>",
    invalidRefs: "引用格式应为 type:id",
    localTimezone: new Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC",
};

const AVAILABILITY_OPTIONS: CalendarAvailability[] = ["free", "busy", "tentative"];
const DISTURBANCE_OPTIONS: CalendarDisturbance[] = ["silent", "async", "urgent", "live"];
const QUESTION_OPTIONS: CalendarAgentQuestionPolicy[] = ["allowed", "async_only", "blocked"];
const AVAILABILITY_COPY: Record<CalendarAvailability, string> = {
    free: "空闲",
    busy: "忙",
    tentative: "暂定",
};
const DISTURBANCE_COPY: Record<CalendarDisturbance, string> = {
    silent: "静默",
    async: "异步",
    urgent: "紧急",
    live: "实时",
};
const QUESTION_COPY: Record<CalendarAgentQuestionPolicy, string> = {
    allowed: "允许提问",
    async_only: "仅异步提问",
    blocked: "禁止提问",
};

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
        formError.value = copy.required;
        return;
    }
    if (new Date(startsAt).getTime() >= new Date(endsAt).getTime()) {
        formError.value = copy.timeOrder;
        return;
    }
    if (isActual.value && !form.value.conclusion.trim()) {
        formError.value = copy.actualRequired;
        return;
    }
    const participants = parseParticipants(form.value.participants);
    if (!participants) {
        formError.value = copy.invalidParticipants;
        return;
    }
    const refs = parseRefs(form.value.refs);
    if (!refs) {
        formError.value = copy.invalidRefs;
        return;
    }
    emit("submit", {
        view: props.view,
        title: form.value.title.trim(),
        description: form.value.description.trim() || null,
        startsAt,
        endsAt,
        timezone: copy.localTimezone,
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
                    {{ isActual ? copy.actualTitle : copy.scheduleTitle }}
                </h2>
                <p v-if="isActual" class="mt-1 max-w-3xl text-xs text-muted-foreground">
                    {{ copy.actualHint }}
                </p>
            </div>
            <Button type="button" variant="ghost" size="sm" @click="emit('cancel')">
                <X class="size-3.5" aria-hidden="true" />
                {{ copy.cancel }}
            </Button>
        </div>

        <div class="grid gap-3 md:grid-cols-2">
            <label class="flex flex-col gap-1 text-xs md:col-span-2">
                <span>{{ copy.title }}</span>
                <input
                    v-model="form.title"
                    maxlength="200"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    data-testid="calendar-form-title"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs md:col-span-2">
                <span>{{ copy.description }}</span>
                <textarea
                    v-model="form.description"
                    maxlength="20000"
                    class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 text-sm"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ copy.startsAt }}</span>
                <input
                    v-model="form.startsAt"
                    type="datetime-local"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    data-testid="calendar-form-start"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ copy.endsAt }}</span>
                <input
                    v-model="form.endsAt"
                    type="datetime-local"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                    data-testid="calendar-form-end"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ copy.availability }}</span>
                <select
                    v-model="form.availability"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                >
                    <option v-for="value in AVAILABILITY_OPTIONS" :key="value" :value="value">
                        {{ AVAILABILITY_COPY[value] }}
                    </option>
                </select>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ copy.disturbance }}</span>
                <select
                    v-model="form.disturbance"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                >
                    <option v-for="value in DISTURBANCE_OPTIONS" :key="value" :value="value">
                        {{ DISTURBANCE_COPY[value] }}
                    </option>
                </select>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ copy.agentQuestions }}</span>
                <select
                    v-model="form.agentQuestionPolicy"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                >
                    <option v-for="value in QUESTION_OPTIONS" :key="value" :value="value">
                        {{ QUESTION_COPY[value] }}
                    </option>
                </select>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ copy.visibility }}</span>
                <select
                    v-model="form.visibility"
                    class="h-8 rounded-md border border-border bg-background px-2 text-sm"
                >
                    <option value="private">{{ copy.private }}</option>
                    <option value="workspace" :disabled="!workspaceScoped">
                        {{ copy.workspace }}
                    </option>
                </select>
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ copy.occurrenceKey }}</span>
                <input
                    v-model="form.occurrenceKey"
                    maxlength="200"
                    class="h-8 rounded-md border border-border bg-background px-2 font-mono text-xs"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ copy.scheduledTask }}</span>
                <input
                    v-model="form.scheduledTaskId"
                    class="h-8 rounded-md border border-border bg-background px-2 font-mono text-xs"
                />
            </label>
            <label v-if="isActual" class="flex flex-col gap-1 text-xs">
                <span>{{ copy.linkedRun }}</span>
                <input
                    v-model="form.linkedRunId"
                    class="h-8 rounded-md border border-border bg-background px-2 font-mono text-xs"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ copy.participants }}</span>
                <textarea
                    v-model="form.participants"
                    class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 font-mono text-xs"
                />
            </label>
            <label class="flex flex-col gap-1 text-xs">
                <span>{{ copy.refs }}</span>
                <textarea
                    v-model="form.refs"
                    class="min-h-16 rounded-md border border-border bg-background px-2 py-1.5 font-mono text-xs"
                />
            </label>
            <label v-if="isActual" class="flex flex-col gap-1 text-xs md:col-span-2">
                <span>{{ copy.conclusion }}</span>
                <textarea
                    v-model="form.conclusion"
                    maxlength="20000"
                    class="min-h-20 rounded-md border border-border bg-background px-2 py-1.5 text-sm"
                    data-testid="calendar-form-conclusion"
                />
            </label>
        </div>

        <label v-if="!isActual" class="flex items-center gap-2 text-xs">
            <input v-model="form.preparationEnabled" type="checkbox" />
            <span>{{ copy.preparation }}</span>
        </label>
        <p v-if="formError || errorText" class="text-xs text-destructive" role="alert">
            {{ formError || errorText }}
        </p>
        <div class="flex justify-end gap-2">
            <Button type="button" variant="ghost" size="sm" @click="emit('cancel')">
                {{ copy.cancel }}
            </Button>
            <Button type="submit" size="sm" :disabled="submitting">
                {{ submitting ? copy.saving : isActual ? copy.saveActual : copy.saveSchedule }}
            </Button>
        </div>
    </form>
</template>
