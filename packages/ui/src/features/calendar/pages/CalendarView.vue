<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRoute } from "vue-router";
import { useI18n } from "vue-i18n";
import { CalendarDays, LoaderCircle, Plus, RefreshCw } from "@lucide/vue";
import { request, workspaceHeaders } from "../../../composables/api";
import { Button } from "../../../components/ui/button";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "../../../components/ui/empty";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "../../../components/ui/tabs";
import { formatDateTime } from "../../../lib/dateFormat";
import { presentCauseError } from "../../../lib/errorMessages";
import CalendarEventCard from "../components/CalendarEventCard.vue";
import CalendarEventForm from "../components/CalendarEventForm.vue";
import {
    AVAILABILITY_LABELS,
    type CalendarBusyBlock,
    type CalendarEventInput,
    type CalendarEventRow,
    type CalendarViewKind,
} from "../components/calendarTypes";

const copy = {
    title: "日历",
    description: "安排回答“什么时候、谁在、能否打扰”；实际只记录本人确认的活动。",
    schedule: "安排",
    actual: "实际",
    addSchedule: "新建日程",
    addActual: "确认实际",
    refresh: "刷新",
    loading: "日历加载中…",
    loadFailed: "日历加载失败",
    createFailed: "创建日程失败",
    actionFailed: "更新日程失败",
    emptySchedule: "还没有安排",
    emptyScheduleDesc: "新建议程，或接受 Agent/他人提出的时间安排。",
    emptyActual: "还没有本人确认的实际活动",
    emptyActualDesc: "实际视图不会从 run、任务或文件事件自动推断；请由本人明确确认。",
    actualHint: "实际视图只显示本人确认的记录，并单独标注 Agent 上报。",
    teamBusy: "团队忙闲",
    teamBusyHint: "工作区成员只看到时间块、归属与忙闲，不显示日程标题、说明或参与者。",
    teamBusyLoading: "团队忙闲加载中…",
    teamBusyFailed: "团队忙闲加载失败",
    teamBusyEmpty: "此时间窗内没有可显示的忙闲块",
    noWorkspace: "通过 ?workspaceId 打开工作区过滤后，才显示团队忙闲。",
    privateDetail: "私有日程",
    busyWindow: "时间窗",
} as const;

const route = useRoute();
const { t } = useI18n();
const workspaceId = computed(() => String(route.query.workspaceId ?? "").trim());
const activeView = ref<CalendarViewKind>("schedule");
const events = ref<CalendarEventRow[]>([]);
const loading = ref(false);
const error = ref("");
const formOpen = ref(false);
const formView = ref<CalendarViewKind>("schedule");
const formBusy = ref(false);
const formError = ref("");
const actionBusy = ref("");
const actionError = ref("");
const busyBlocks = ref<CalendarBusyBlock[]>([]);
const busyLoading = ref(false);
const busyError = ref("");
let loadSequence = 0;
let busySequence = 0;

function windowFor(view: CalendarViewKind): { from: string; to: string } {
    const now = new Date();
    if (view === "actual") {
        return {
            from: new Date(now.getTime() - 30 * 24 * 60 * 60 * 1000).toISOString(),
            to: new Date(now.getTime() + 24 * 60 * 60 * 1000).toISOString(),
        };
    }
    return {
        from: new Date(now.getTime() - 24 * 60 * 60 * 1000).toISOString(),
        to: new Date(now.getTime() + 30 * 24 * 60 * 60 * 1000).toISOString(),
    };
}

function headers(): Record<string, string> | undefined {
    return workspaceId.value ? workspaceHeaders(workspaceId.value) : undefined;
}

async function load(): Promise<void> {
    const sequence = ++loadSequence;
    const view = activeView.value;
    const window = windowFor(view);
    loading.value = true;
    error.value = "";
    actionError.value = "";
    try {
        const query = new URLSearchParams({
            view,
            from: window.from,
            to: window.to,
        });
        if (workspaceId.value) query.set("workspaceId", workspaceId.value);
        const response = await request<{ events: CalendarEventRow[] }>(
            `/calendar/events?${query.toString()}`,
            { headers: headers() },
        );
        if (sequence !== loadSequence) return;
        events.value = Array.isArray(response.events) ? response.events : [];
    } catch (cause) {
        if (sequence !== loadSequence) return;
        events.value = [];
        error.value = presentCauseError(t, cause, copy.loadFailed).copy;
    } finally {
        if (sequence === loadSequence) loading.value = false;
    }
}

async function loadBusy(): Promise<void> {
    if (!workspaceId.value) {
        busyBlocks.value = [];
        busyError.value = "";
        return;
    }
    const sequence = ++busySequence;
    const window = windowFor("schedule");
    busyLoading.value = true;
    busyError.value = "";
    try {
        const query = new URLSearchParams({ from: window.from, to: window.to });
        const response = await request<{ blocks: CalendarBusyBlock[] }>(
            `/workspaces/${encodeURIComponent(workspaceId.value)}/calendar/availability?${query.toString()}`,
            { headers: headers() },
        );
        if (sequence !== busySequence) return;
        busyBlocks.value = Array.isArray(response.blocks) ? response.blocks : [];
    } catch (cause) {
        if (sequence !== busySequence) return;
        busyBlocks.value = [];
        busyError.value = presentCauseError(t, cause, copy.teamBusyFailed).copy;
    } finally {
        if (sequence === busySequence) busyLoading.value = false;
    }
}

function openForm(): void {
    formView.value = activeView.value;
    formError.value = "";
    formOpen.value = true;
}

async function createEvent(input: CalendarEventInput): Promise<void> {
    formBusy.value = true;
    formError.value = "";
    try {
        await request("/calendar/events", {
            method: "POST",
            headers: headers(),
            body: JSON.stringify({
                workspaceId: workspaceId.value || null,
                ...input,
            }),
        });
        formOpen.value = false;
        await Promise.all([load(), loadBusy()]);
    } catch (cause) {
        formError.value = presentCauseError(t, cause, copy.createFailed).copy;
    } finally {
        formBusy.value = false;
    }
}

async function patchEvent(
    event: CalendarEventRow,
    action: "accept" | "decline" | "cancel" | "reschedule",
    extra: Record<string, string> = {},
): Promise<void> {
    actionBusy.value = `${event.id}:${action}`;
    actionError.value = "";
    try {
        await request(`/calendar/events/${encodeURIComponent(event.id)}`, {
            method: "PATCH",
            headers: headers(),
            body: JSON.stringify({
                action,
                expectedRevision: event.revision,
                ...extra,
            }),
        });
        await Promise.all([load(), loadBusy()]);
    } catch (cause) {
        actionError.value = presentCauseError(t, cause, copy.actionFailed).copy;
    } finally {
        actionBusy.value = "";
    }
}

function reschedule(
    event: CalendarEventRow,
    values: { startsAt: string; endsAt: string; timezone: string },
): void {
    void patchEvent(event, "reschedule", values);
}

function eventBusy(event: CalendarEventRow): boolean {
    return actionBusy.value.startsWith(`${event.id}:`);
}

watch([workspaceId, activeView], () => {
    void load();
});

watch(workspaceId, () => {
    void loadBusy();
});

onMounted(() => {
    void load();
    void loadBusy();
});
</script>

<template>
    <section
        class="flex h-full min-h-0 flex-col gap-4 overflow-y-auto p-6"
        data-testid="calendar-page"
    >
        <header class="flex flex-wrap items-start justify-between gap-2">
            <div class="min-w-0">
                <h1 class="flex items-center gap-2 text-lg font-semibold">
                    <CalendarDays class="size-5 text-muted-foreground" aria-hidden="true" />
                    {{ copy.title }}
                </h1>
                <p class="mt-1 max-w-3xl text-sm text-muted-foreground">{{ copy.description }}</p>
            </div>
            <div class="flex shrink-0 flex-wrap items-center gap-1.5">
                <Button
                    variant="ghost"
                    size="sm"
                    @click="
                        load();
                        loadBusy();
                    "
                >
                    <RefreshCw class="size-3.5" aria-hidden="true" />
                    {{ copy.refresh }}
                </Button>
                <Button size="sm" data-testid="calendar-add" @click="openForm">
                    <Plus class="size-3.5" aria-hidden="true" />
                    {{ activeView === "actual" ? copy.addActual : copy.addSchedule }}
                </Button>
            </div>
        </header>

        <CalendarEventForm
            v-if="formOpen"
            :view="formView"
            :submitting="formBusy"
            :error-text="formError"
            :workspace-scoped="Boolean(workspaceId)"
            @submit="createEvent"
            @cancel="formOpen = false"
        />

        <div
            class="rounded-lg border border-border bg-muted/20 p-3"
            data-testid="calendar-team-busy"
        >
            <div class="flex flex-wrap items-center justify-between gap-2">
                <div>
                    <h2 class="text-sm font-medium">{{ copy.teamBusy }}</h2>
                    <p class="text-xs text-muted-foreground">{{ copy.teamBusyHint }}</p>
                </div>
                <span class="text-xs text-muted-foreground"> {{ copy.busyWindow }} · 30d </span>
            </div>
            <p v-if="!workspaceId" class="mt-2 text-xs text-muted-foreground">
                {{ copy.noWorkspace }}
            </p>
            <p v-else-if="busyLoading" class="mt-2 text-xs text-muted-foreground">
                {{ copy.teamBusyLoading }}
            </p>
            <p v-else-if="busyError" class="mt-2 text-xs text-destructive" role="alert">
                {{ copy.teamBusyFailed }}
            </p>
            <p v-else-if="busyBlocks.length === 0" class="mt-2 text-xs text-muted-foreground">
                {{ copy.teamBusyEmpty }}
            </p>
            <div v-else class="mt-2 flex flex-wrap gap-1.5">
                <span
                    v-for="block in busyBlocks"
                    :key="`${block.ownerUserId}:${block.startsAt}:${block.endsAt}`"
                    class="rounded border border-border bg-background px-2 py-1 text-[11px]"
                >
                    {{ block.ownerUserId.slice(0, 8) }} ·
                    {{ AVAILABILITY_LABELS[block.availability] }} ·
                    {{ formatDateTime(block.startsAt, "—") }}–{{
                        formatDateTime(block.endsAt, "—")
                    }}
                </span>
            </div>
        </div>

        <p v-if="actionError" class="text-sm text-destructive" role="alert">
            {{ actionError }}
        </p>

        <div v-if="loading" class="flex items-center gap-2 text-sm text-muted-foreground">
            <LoaderCircle class="size-4 animate-spin" aria-hidden="true" />
            {{ copy.loading }}
        </div>
        <div
            v-else-if="error"
            class="flex items-center gap-2 text-sm text-destructive"
            role="alert"
        >
            <span>{{ error }}</span>
            <Button variant="outline" size="sm" @click="load">{{ t("common.retry") }}</Button>
        </div>
        <Tabs v-else v-model="activeView" class="min-h-0 flex-1">
            <TabsList class="w-fit">
                <TabsTrigger value="schedule" data-testid="calendar-tab-schedule">
                    {{ copy.schedule }}
                </TabsTrigger>
                <TabsTrigger value="actual" data-testid="calendar-tab-actual">
                    {{ copy.actual }}
                </TabsTrigger>
            </TabsList>
            <TabsContent value="schedule" class="mt-3">
                <Empty v-if="events.length === 0" data-testid="calendar-empty-schedule">
                    <EmptyHeader>
                        <EmptyTitle>{{ copy.emptySchedule }}</EmptyTitle>
                        <EmptyDescription>{{ copy.emptyScheduleDesc }}</EmptyDescription>
                    </EmptyHeader>
                </Empty>
                <div v-else class="flex flex-col gap-2">
                    <CalendarEventCard
                        v-for="event in events"
                        :key="event.id"
                        :event="event"
                        :busy="eventBusy(event)"
                        @accept="patchEvent(event, 'accept')"
                        @decline="patchEvent(event, 'decline')"
                        @cancel="patchEvent(event, 'cancel')"
                        @reschedule="
                            (startsAt, endsAt, timezone) =>
                                reschedule(event, { startsAt, endsAt, timezone })
                        "
                    />
                </div>
            </TabsContent>
            <TabsContent value="actual" class="mt-3">
                <p class="mb-2 text-xs text-muted-foreground">{{ copy.actualHint }}</p>
                <Empty v-if="events.length === 0" data-testid="calendar-empty-actual">
                    <EmptyHeader>
                        <EmptyTitle>{{ copy.emptyActual }}</EmptyTitle>
                        <EmptyDescription>{{ copy.emptyActualDesc }}</EmptyDescription>
                    </EmptyHeader>
                </Empty>
                <div v-else class="flex flex-col gap-2">
                    <CalendarEventCard
                        v-for="event in events"
                        :key="event.id"
                        :event="event"
                        :busy="eventBusy(event)"
                    />
                </div>
            </TabsContent>
        </Tabs>
    </section>
</template>
