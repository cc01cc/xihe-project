<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRoute } from "vue-router";
import { useI18n } from "vue-i18n";
import {
    CalendarDays,
    ChevronLeft,
    ChevronRight,
    LoaderCircle,
    Plus,
    RefreshCw,
} from "@lucide/vue";
import { request, workspaceHeaders } from "../../../composables/api";
import { Button } from "../../../components/ui/button";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../../components/ui/collapsible";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "../../../components/ui/empty";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "../../../components/ui/tabs";
import { presentCauseError, type ErrorPresentation } from "../../../lib/errorMessages";
import CalendarEventCard from "../components/CalendarEventCard.vue";
import CalendarEventForm from "../components/CalendarEventForm.vue";
import CalendarDayPeek from "../components/CalendarDayPeek.vue";
import CalendarMonthView from "../components/CalendarMonthView.vue";
import CalendarSidebar from "../components/CalendarSidebar.vue";
import CalendarWeekView from "../components/CalendarWeekView.vue";
import {
    type CalendarBusyBlock,
    type CalendarEventInput,
    type CalendarEventRow,
    type CalendarViewKind,
} from "../components/calendarTypes";
import {
    addCalendarDays,
    buildCalendarDayLayout,
    calendarDayKey,
    calendarRangeLabel,
    monthLoadWindow,
    monthLabel,
    startOfLocalDay,
    startOfCalendarWeek,
    weekLoadWindow,
    type CalendarDateWindow,
    type CalendarScheduleLayout,
} from "../components/calendarTime";
import { focusIdFor, parseFocusTarget } from "../../../lib/entityRoutes";

const route = useRoute();
const { t, locale } = useI18n();
const workspaceId = computed(() => String(route.query.workspaceId ?? "").trim());
const activeView = ref<CalendarViewKind>("schedule");
const scheduleLayout = ref<CalendarScheduleLayout>("month");
const actualLayout = ref<CalendarScheduleLayout>("month");
const anchorDate = ref(initialAnchorDate());
const actualSelectedDate = ref(startOfLocalDay(new Date()));
const events = ref<CalendarEventRow[]>([]);
const loading = ref(false);
const error = ref<ErrorPresentation | null>(null);
const formOpen = ref(false);
const formView = ref<CalendarViewKind>("schedule");
const formBusy = ref(false);
const formError = ref("");
const actionBusy = ref("");
const actionError = ref("");
const selectedGridEventId = ref("");
const busyBlocks = ref<CalendarBusyBlock[]>([]);
const busyLoading = ref(false);
const busyError = ref("");
const showPersonal = ref(true);
const showTeam = ref(true);
let loadSequence = 0;
let busySequence = 0;
const focusTarget = computed(() => parseFocusTarget(route.query));
const focusedCalendarId = computed(() => focusIdFor(focusTarget.value, "calendar"));
const focusedCalendarEvent = computed(
    () => events.value.find((event) => event.id === focusedCalendarId.value) ?? null,
);
let focusApplied = false;

const visibleEvents = computed(() => (showPersonal.value ? events.value : []));
const visibleBusyBlocks = computed(() => (showTeam.value ? busyBlocks.value : []));

function initialAnchorDate(): Date {
    const requested = String(route.query.anchor ?? "").trim();
    const parsed = requested ? new Date(`${requested}T00:00:00`) : null;
    return parsed && !Number.isNaN(parsed.getTime()) ? parsed : new Date();
}

function windowFor(view: CalendarViewKind): CalendarDateWindow {
    const now = new Date();
    if (view === "actual") {
        if (actualLayout.value === "month") return monthLoadWindow(anchorDate.value);
        if (actualLayout.value === "week") return weekLoadWindow(anchorDate.value);
        return {
            from: new Date(now.getTime() - 30 * 24 * 60 * 60 * 1000).toISOString(),
            to: new Date(now.getTime() + 24 * 60 * 60 * 1000).toISOString(),
        };
    }
    if (scheduleLayout.value === "week") return weekLoadWindow(anchorDate.value);
    if (scheduleLayout.value === "month") return monthLoadWindow(anchorDate.value);
    return {
        from: new Date(now.getTime() - 24 * 60 * 60 * 1000).toISOString(),
        to: new Date(now.getTime() + 30 * 24 * 60 * 60 * 1000).toISOString(),
    };
}

function windowForBusy(): CalendarDateWindow {
    if (activeView.value === "schedule") return windowFor("schedule");
    return windowFor("actual");
}

const layoutLabel = computed(() => {
    if (activeView.value === "actual") {
        if (actualLayout.value === "month") return monthLabel(anchorDate.value, locale.value);
        if (actualLayout.value === "week") {
            const start = startOfCalendarWeek(anchorDate.value);
            return calendarRangeLabel(start, addCalendarDays(start, 6), locale.value);
        }
        return "";
    }
    if (scheduleLayout.value === "week") {
        const start = startOfCalendarWeek(anchorDate.value);
        const end = addCalendarDays(start, 6);
        return calendarRangeLabel(start, end, locale.value);
    }
    if (scheduleLayout.value === "month") return monthLabel(anchorDate.value, locale.value);
    return "";
});

const loadingLabel = computed(() => {
    if (scheduleLayout.value === "week") return t("workspaceNav.calendarPage.loadingWeek");
    if (scheduleLayout.value === "month") return t("workspaceNav.calendarPage.loadingMonth");
    return t("workspaceNav.calendarPage.loading");
});

const busyWindowLabel = computed(() => {
    if (activeView.value === "actual") {
        if (actualLayout.value === "month") return t("workspaceNav.calendarPage.busyThisMonth");
        if (actualLayout.value === "week") return t("workspaceNav.calendarPage.busyThisWeek");
        return t("workspaceNav.calendarPage.busyPast30Days");
    }
    if (scheduleLayout.value === "week") return t("workspaceNav.calendarPage.busyThisWeek");
    if (scheduleLayout.value === "month") return t("workspaceNav.calendarPage.busyThisMonth");
    return t("workspaceNav.calendarPage.busyNext30Days");
});

const layoutOptions = computed((): Array<{ key: CalendarScheduleLayout; label: string }> => [
    { key: "list", label: t("workspaceNav.calendarPage.layoutList") },
    { key: "week", label: t("workspaceNav.calendarPage.layoutWeek") },
    { key: "month", label: t("workspaceNav.calendarPage.layoutMonth") },
]);
const actualLayoutOptions = computed(
    (): Array<{ key: CalendarScheduleLayout; label: string }> => layoutOptions.value,
);
const actualSelectedKey = computed(() => calendarDayKey(actualSelectedDate.value));
const selectedGridKey = computed(() => calendarDayKey(anchorDate.value));
const actualDayEvents = computed(() => {
    const layout = buildCalendarDayLayout(visibleEvents.value, actualSelectedDate.value);
    return layout?.segments.map((segment) => segment.event) ?? [];
});
const actualDayLabel = computed(() =>
    new Intl.DateTimeFormat(locale.value.startsWith("zh") ? "zh-Hans" : "en", {
        weekday: "long",
        month: "long",
        day: "numeric",
    }).format(actualSelectedDate.value),
);

const selectedGridEvent = computed(
    () => visibleEvents.value.find((event) => event.id === selectedGridEventId.value) ?? null,
);

const actualMonthAnchor = computed(() => {
    const month = calendarDayKey(anchorDate.value).slice(0, 7);
    const grouped = new Map<string, CalendarEventRow>();
    const counts = new Map<string, number>();
    for (const event of visibleEvents.value) {
        if (event.view !== "actual") continue;
        const key = calendarDayKey(new Date(event.startsAt)).slice(0, 7);
        if (key !== month) continue;
        const day = calendarDayKey(new Date(event.startsAt));
        counts.set(day, (counts.get(day) ?? 0) + 1);
        const current = grouped.get(day);
        if (
            !current ||
            (current.actualSource === "human_confirmed" && event.actualSource !== "human_confirmed")
        ) {
            grouped.set(day, event);
        }
    }
    return [...grouped.entries()]
        .sort(
            ([leftDay], [rightDay]) =>
                (counts.get(rightDay) ?? 0) - (counts.get(leftDay) ?? 0) ||
                leftDay.localeCompare(rightDay),
        )
        .map(([, event]) => event)[0];
});

const scheduleLayoutOptions: CalendarScheduleLayout[] = ["list", "week", "month"];

function shiftPeriod(amount: number): void {
    if (activeView.value === "actual") {
        if (actualLayout.value === "month") {
            anchorDate.value = new Date(
                anchorDate.value.getFullYear(),
                anchorDate.value.getMonth() + amount,
                1,
            );
        } else if (actualLayout.value === "week") {
            anchorDate.value = addCalendarDays(anchorDate.value, amount * 7);
        }
        return;
    }
    if (scheduleLayout.value === "week") {
        anchorDate.value = addCalendarDays(anchorDate.value, amount * 7);
        return;
    }
    if (scheduleLayout.value === "month") {
        anchorDate.value = new Date(
            anchorDate.value.getFullYear(),
            anchorDate.value.getMonth() + amount,
            1,
        );
    }
}

function jumpToToday(): void {
    anchorDate.value = new Date();
}

function selectDate(date: Date): void {
    anchorDate.value = date;
}

function selectLayout(layout: CalendarScheduleLayout): void {
    scheduleLayout.value = layout;
    if (layout === "month") {
        actualSelectedDate.value = startOfLocalDay(anchorDate.value);
    }
}

function selectActualLayout(layout: CalendarScheduleLayout): void {
    actualLayout.value = layout;
    if (layout === "month") {
        actualSelectedDate.value = startOfLocalDay(anchorDate.value);
    }
}

function selectGridEventAt(eventId: string): void {
    selectedGridEventId.value = eventId;
    const selected = visibleEvents.value.find((event) => event.id === eventId);
    if (selected) anchorDate.value = startOfLocalDay(new Date(selected.startsAt));
}

function openPeekEvent(eventId: string): void {
    selectGridEventAt(eventId);
    scheduleLayout.value = "week";
    actualLayout.value = "week";
}

/**
 * `?focus=calendar:<id>` is a cross-page deep link. Resolve it only after the
 * event list for the active view has loaded: switching views or guessing a
 * workspace before that would land on the wrong month or hide the entity.
 */
function applyCalendarFocus(): void {
    if (focusApplied) return;
    const focused = focusedCalendarEvent.value;
    if (!focused) return;
    focusApplied = true;
    const target = startOfLocalDay(new Date(focused.startsAt));
    anchorDate.value = target;
    actualSelectedDate.value = target;
    selectedGridEventId.value = focused.id;
    if (focused.view === "actual") {
        activeView.value = "actual";
        actualLayout.value = "week";
    } else {
        activeView.value = "schedule";
        scheduleLayout.value = "week";
    }
}

function syncMonthSelection(date: Date): void {
    const target = startOfLocalDay(date);
    actualSelectedDate.value = target;
    const layout = buildCalendarDayLayout(visibleEvents.value, target);
    if (layout.segments.length > 0) return;
    const nearest = [...visibleEvents.value]
        .map((row) => ({ row, time: new Date(row.startsAt).getTime() }))
        .filter((entry) => Number.isFinite(entry.time))
        .sort(
            (left, right) =>
                Math.abs(left.time - target.getTime()) - Math.abs(right.time - target.getTime()),
        )[0];
    if (nearest) actualSelectedDate.value = startOfLocalDay(new Date(nearest.row.startsAt));
}

function syncActualSelection(): void {
    if (activeView.value !== "actual" || actualLayout.value !== "month") return;
    const anchorMonth = calendarDayKey(anchorDate.value).slice(0, 7);
    const selectedMonth = calendarDayKey(actualSelectedDate.value).slice(0, 7);
    if (selectedMonth === anchorMonth && actualDayEvents.value.length > 0) return;
    actualSelectedDate.value = actualMonthAnchor.value
        ? startOfLocalDay(new Date(actualMonthAnchor.value.startsAt))
        : startOfLocalDay(anchorDate.value);
}

function handleLayoutKeydown(event: KeyboardEvent): void {
    if (!["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown", "Home", "End"].includes(event.key)) {
        return;
    }
    const current = scheduleLayoutOptions.indexOf(scheduleLayout.value);
    let next = current;
    if (event.key === "Home") next = 0;
    else if (event.key === "End") next = scheduleLayoutOptions.length - 1;
    else if (event.key === "ArrowLeft" || event.key === "ArrowUp") {
        next = (current - 1 + scheduleLayoutOptions.length) % scheduleLayoutOptions.length;
    } else {
        next = (current + 1) % scheduleLayoutOptions.length;
    }
    const layout = scheduleLayoutOptions[next];
    if (!layout) return;
    event.preventDefault();
    selectLayout(layout);
    const buttons = (event.currentTarget as HTMLElement).querySelectorAll<HTMLButtonElement>(
        '[data-testid^="calendar-layout-"]',
    );
    buttons[next]?.focus();
}

function handleActualLayoutKeydown(event: KeyboardEvent): void {
    if (!["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown", "Home", "End"].includes(event.key)) {
        return;
    }
    const current = scheduleLayoutOptions.indexOf(actualLayout.value);
    let next = current;
    if (event.key === "Home") next = 0;
    else if (event.key === "End") next = scheduleLayoutOptions.length - 1;
    else if (event.key === "ArrowLeft" || event.key === "ArrowUp") {
        next = (current - 1 + scheduleLayoutOptions.length) % scheduleLayoutOptions.length;
    } else {
        next = (current + 1) % scheduleLayoutOptions.length;
    }
    const layout = scheduleLayoutOptions[next];
    if (!layout) return;
    event.preventDefault();
    selectActualLayout(layout);
    const buttons = (event.currentTarget as HTMLElement).querySelectorAll<HTMLButtonElement>(
        '[data-testid^="calendar-actual-layout-"]',
    );
    buttons[next]?.focus();
}

function headers(): Record<string, string> | undefined {
    return workspaceId.value ? workspaceHeaders(workspaceId.value) : undefined;
}

async function load(): Promise<void> {
    const sequence = ++loadSequence;
    const view = activeView.value;
    const window = windowFor(view);
    loading.value = true;
    error.value = null;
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
        applyCalendarFocus();
        syncActualSelection();
        if (
            selectedGridEventId.value &&
            !events.value.some((event) => event.id === selectedGridEventId.value)
        ) {
            selectedGridEventId.value = "";
        }
    } catch (cause) {
        if (sequence !== loadSequence) return;
        events.value = [];
        error.value = presentCauseError(t, cause, t("workspaceNav.calendarPage.loadFailed"));
    } finally {
        if (sequence === loadSequence) loading.value = false;
    }
}

async function loadBusy(): Promise<void> {
    if (!workspaceId.value) {
        busySequence += 1;
        busyBlocks.value = [];
        busyLoading.value = false;
        busyError.value = "";
        return;
    }
    const sequence = ++busySequence;
    const window = windowForBusy();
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
        busyError.value = presentCauseError(
            t,
            cause,
            t("workspaceNav.calendarPage.busyLoadFailed"),
        ).copy;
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
        formError.value = presentCauseError(
            t,
            cause,
            t("workspaceNav.calendarPage.createFailed"),
        ).copy;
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
        actionError.value = presentCauseError(
            t,
            cause,
            t("workspaceNav.calendarPage.actionFailed"),
        ).copy;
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

watch([workspaceId, activeView, scheduleLayout, actualLayout, anchorDate], () => {
    void load();
    void loadBusy();
});

onMounted(() => {
    void load();
    void loadBusy();
});
</script>

<template>
    <main
        id="main-content"
        tabindex="-1"
        class="flex h-full min-h-0 flex-col gap-4 overflow-y-auto p-4 sm:p-6"
        data-testid="calendar-page"
    >
        <header class="flex flex-wrap items-start justify-between gap-2">
            <div class="min-w-0">
                <h1 class="flex items-center gap-2 text-lg font-semibold">
                    <CalendarDays class="size-5 text-muted-foreground" aria-hidden="true" />
                    {{ t("workspaceNav.calendarPage.title") }}
                </h1>
                <p class="mt-1 max-w-3xl text-sm text-muted-foreground">
                    {{ t("workspaceNav.calendarPage.description") }}
                </p>
            </div>
            <div class="flex shrink-0 flex-wrap items-center gap-1.5">
                <Button
                    variant="ghost"
                    size="sm"
                    data-testid="calendar-refresh"
                    @click="
                        load();
                        loadBusy();
                    "
                >
                    <RefreshCw class="size-3.5" aria-hidden="true" />
                    {{ t("workspaceNav.calendarPage.refresh") }}
                </Button>
                <Button size="sm" data-testid="calendar-add" @click="openForm">
                    <Plus class="size-3.5" aria-hidden="true" />
                    {{
                        activeView === "actual"
                            ? t("workspaceNav.calendarPage.addActual")
                            : t("workspaceNav.calendarPage.addSchedule")
                    }}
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

        <p v-if="actionError" class="text-sm text-destructive" role="alert">
            {{ actionError }}
        </p>

        <div class="grid min-w-0 gap-4 lg:grid-cols-[15rem_minmax(0,1fr)]">
            <CalendarSidebar
                :anchor="anchorDate"
                :busy-blocks="busyBlocks"
                :busy-loading="busyLoading"
                :busy-error="busyError"
                :busy-window-label="busyWindowLabel"
                :show-personal="showPersonal"
                :show-team="showTeam"
                @select-date="selectDate"
                @new-event="openForm"
                @update:show-personal="showPersonal = $event"
                @update:show-team="showTeam = $event"
            />

            <div class="min-w-0">
                <div
                    v-if="error"
                    class="flex items-center gap-2 text-sm text-destructive"
                    role="alert"
                    data-testid="calendar-error"
                >
                    <div class="min-w-0">
                        <p>{{ t("workspaceNav.calendarPage.loadFailed") }}</p>
                        <p
                            v-if="error.copy !== t('workspaceNav.calendarPage.loadFailed')"
                            class="mt-0.5 text-xs"
                        >
                            {{ error.copy }}
                        </p>
                        <Collapsible v-if="error.code || error.technicalDetail">
                            <CollapsibleTrigger as-child>
                                <button
                                    type="button"
                                    class="mt-1 rounded text-xs text-muted-foreground underline underline-offset-2"
                                    data-testid="calendar-error-detail-toggle"
                                >
                                    {{ t("errors.technicalDetail") }}
                                </button>
                            </CollapsibleTrigger>
                            <CollapsibleContent>
                                <p
                                    v-if="error.code"
                                    class="mt-1 text-xs text-muted-foreground"
                                    data-testid="calendar-error-code"
                                >
                                    {{ t("errors.errorCodeLabel") }}
                                    <code
                                        class="select-all rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px] text-foreground"
                                        >{{ error.code }}</code
                                    >
                                </p>
                                <pre
                                    v-if="error.technicalDetail"
                                    class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                                    data-testid="calendar-error-detail-body"
                                    >{{ error.technicalDetail }}</pre>
                            </CollapsibleContent>
                        </Collapsible>
                    </div>
                    <Button variant="outline" size="sm" @click="load">{{
                        t("common.retry")
                    }}</Button>
                </div>
                <Tabs v-else v-model="activeView" class="min-h-0 flex-1">
                    <div class="flex flex-wrap items-center justify-between gap-2">
                        <TabsList class="w-fit">
                            <TabsTrigger value="schedule" data-testid="calendar-tab-schedule">
                                {{ t("workspaceNav.calendarPage.scheduleTab") }}
                            </TabsTrigger>
                            <TabsTrigger value="actual" data-testid="calendar-tab-actual">
                                {{ t("workspaceNav.calendarPage.actualTab") }}
                            </TabsTrigger>
                        </TabsList>
                        <p v-if="activeView === 'actual'" class="text-xs text-muted-foreground">
                            {{ t("workspaceNav.calendarPage.actualHint") }}
                        </p>
                    </div>
                    <TabsContent value="schedule" class="mt-3">
                        <div class="mb-3 flex min-w-0 flex-wrap items-center justify-between gap-2">
                            <div
                                class="flex flex-wrap items-center gap-1"
                                role="group"
                                :aria-label="t('workspaceNav.calendarPage.layoutLabel')"
                                data-testid="calendar-layout-switcher"
                                @keydown="handleLayoutKeydown"
                            >
                                <button
                                    v-for="option in layoutOptions"
                                    :key="option.key"
                                    type="button"
                                    class="rounded-md border px-2.5 py-1 text-xs transition-colors focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                                    :class="
                                        scheduleLayout === option.key
                                            ? 'border-selected-indicator bg-selected-bg text-selected-fg'
                                            : 'border-border text-muted-foreground hover:bg-muted'
                                    "
                                    :aria-pressed="scheduleLayout === option.key"
                                    :tabindex="scheduleLayout === option.key ? 0 : -1"
                                    :data-testid="`calendar-layout-${option.key}`"
                                    @click="selectLayout(option.key)"
                                >
                                    {{ option.label }}
                                </button>
                            </div>
                            <div
                                v-if="scheduleLayout !== 'list'"
                                class="flex min-w-0 items-center gap-1"
                            >
                                <Button
                                    variant="ghost"
                                    size="icon-sm"
                                    type="button"
                                    :aria-label="t('workspaceNav.calendarPage.previousPeriod')"
                                    data-testid="calendar-period-prev"
                                    @click="shiftPeriod(-1)"
                                >
                                    <ChevronLeft aria-hidden="true" />
                                </Button>
                                <span
                                    class="min-w-0 truncate text-xs text-muted-foreground"
                                    data-testid="calendar-period-label"
                                >
                                    {{ layoutLabel }}
                                </span>
                                <Button
                                    variant="ghost"
                                    size="icon-sm"
                                    type="button"
                                    :aria-label="t('workspaceNav.calendarPage.nextPeriod')"
                                    data-testid="calendar-period-next"
                                    @click="shiftPeriod(1)"
                                >
                                    <ChevronRight aria-hidden="true" />
                                </Button>
                                <Button
                                    variant="outline"
                                    size="sm"
                                    type="button"
                                    data-testid="calendar-period-today"
                                    @click="jumpToToday"
                                >
                                    {{ t("workspaceNav.calendarPage.today") }}
                                </Button>
                            </div>
                        </div>

                        <div
                            v-if="loading"
                            class="flex items-center gap-2 text-sm text-muted-foreground"
                            data-testid="calendar-loading"
                        >
                            <LoaderCircle class="size-4 animate-spin" aria-hidden="true" />
                            {{ loadingLabel }}
                        </div>
                        <Empty
                            v-else-if="visibleEvents.length === 0 && scheduleLayout === 'list'"
                            data-testid="calendar-empty-schedule"
                        >
                            <EmptyHeader>
                                <EmptyTitle>{{
                                    t("workspaceNav.calendarPage.emptyScheduleTitle")
                                }}</EmptyTitle>
                                <EmptyDescription>{{
                                    t("workspaceNav.calendarPage.emptyScheduleBody")
                                }}</EmptyDescription>
                            </EmptyHeader>
                        </Empty>
                        <div
                            v-else-if="scheduleLayout === 'week'"
                            class="min-w-0"
                            data-testid="calendar-week-layout"
                        >
                            <CalendarWeekView
                                :events="visibleEvents"
                                :busy-blocks="visibleBusyBlocks"
                                :anchor="anchorDate"
                                @select="selectGridEventAt"
                            />
                        </div>
                        <CalendarMonthView
                            v-else-if="scheduleLayout === 'month'"
                            :events="visibleEvents"
                            :anchor="anchorDate"
                            :selected-key="selectedGridKey"
                            @select="selectDate"
                        />
                        <CalendarDayPeek
                            v-if="scheduleLayout === 'month'"
                            class="mt-2"
                            :events="visibleEvents"
                            :date="anchorDate"
                            :focused-event-id="selectedGridEventId"
                            @open="openPeekEvent"
                        />
                        <div v-else class="flex flex-col gap-2">
                            <CalendarEventCard
                                v-for="event in visibleEvents"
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
                        <div
                            v-if="selectedGridEvent && scheduleLayout !== 'list'"
                            class="mt-3"
                            data-testid="calendar-grid-selected"
                        >
                            <CalendarEventCard
                                :event="selectedGridEvent"
                                :busy="eventBusy(selectedGridEvent)"
                                @accept="patchEvent(selectedGridEvent, 'accept')"
                                @decline="patchEvent(selectedGridEvent, 'decline')"
                                @cancel="patchEvent(selectedGridEvent, 'cancel')"
                                @reschedule="
                                    (startsAt, endsAt, timezone) =>
                                        selectedGridEvent &&
                                        reschedule(selectedGridEvent, {
                                            startsAt,
                                            endsAt,
                                            timezone,
                                        })
                                "
                            />
                        </div>
                    </TabsContent>
                    <TabsContent value="actual" class="mt-3">
                        <div class="mb-3 flex min-w-0 flex-wrap items-center justify-between gap-2">
                            <div
                                class="flex flex-wrap items-center gap-1"
                                role="group"
                                :aria-label="t('workspaceNav.calendarPage.actualLayoutLabel')"
                                data-testid="calendar-actual-layout-switcher"
                                @keydown="handleActualLayoutKeydown"
                            >
                                <button
                                    v-for="option in actualLayoutOptions"
                                    :key="option.key"
                                    type="button"
                                    class="rounded-md border px-2.5 py-1 text-xs transition-colors focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                                    :class="
                                        actualLayout === option.key
                                            ? 'border-selected-indicator bg-selected-bg text-selected-fg'
                                            : 'border-border text-muted-foreground hover:bg-muted'
                                    "
                                    :aria-pressed="actualLayout === option.key"
                                    :data-testid="`calendar-actual-layout-${option.key}`"
                                    @click="selectActualLayout(option.key)"
                                >
                                    {{ option.label }}
                                </button>
                            </div>
                            <div
                                v-if="actualLayout === 'month'"
                                class="flex min-w-0 items-center gap-1"
                            >
                                <Button
                                    variant="ghost"
                                    size="icon-sm"
                                    type="button"
                                    :aria-label="t('workspaceNav.calendarPage.previousPeriod')"
                                    data-testid="calendar-actual-period-prev"
                                    @click="shiftPeriod(-1)"
                                >
                                    <ChevronLeft aria-hidden="true" />
                                </Button>
                                <span
                                    class="min-w-0 truncate text-xs text-muted-foreground"
                                    data-testid="calendar-actual-period-label"
                                >
                                    {{ layoutLabel }}
                                </span>
                                <Button
                                    variant="ghost"
                                    size="icon-sm"
                                    type="button"
                                    :aria-label="t('workspaceNav.calendarPage.nextPeriod')"
                                    data-testid="calendar-actual-period-next"
                                    @click="shiftPeriod(1)"
                                >
                                    <ChevronRight aria-hidden="true" />
                                </Button>
                                <Button
                                    variant="outline"
                                    size="sm"
                                    type="button"
                                    data-testid="calendar-actual-period-today"
                                    @click="jumpToToday"
                                >
                                    {{ t("workspaceNav.calendarPage.today") }}
                                </Button>
                            </div>
                        </div>
                        <div
                            v-if="loading"
                            class="flex items-center gap-2 text-sm text-muted-foreground"
                            data-testid="calendar-actual-loading"
                        >
                            <LoaderCircle class="size-4 animate-spin" aria-hidden="true" />
                            {{ loadingLabel }}
                        </div>
                        <Empty
                            v-else-if="visibleEvents.length === 0"
                            data-testid="calendar-empty-actual"
                        >
                            <EmptyHeader>
                                <EmptyTitle>{{
                                    t("workspaceNav.calendarPage.emptyActualTitle")
                                }}</EmptyTitle>
                                <EmptyDescription>{{
                                    t("workspaceNav.calendarPage.emptyActualBody")
                                }}</EmptyDescription>
                            </EmptyHeader>
                        </Empty>
                        <div
                            v-else-if="actualLayout === 'month'"
                            class="flex min-w-0 flex-col gap-3"
                            data-testid="calendar-actual-month-layout"
                        >
                            <CalendarMonthView
                                :events="visibleEvents"
                                :anchor="anchorDate"
                                :selected-key="actualSelectedKey"
                                :show-event-time="true"
                                :show-event-status="true"
                                :show-event-source="true"
                                :empty-title="t('workspaceNav.calendarPage.month.emptyActualTitle')"
                                :empty-body="t('workspaceNav.calendarPage.month.emptyActualBody')"
                                @select="syncMonthSelection"
                            />
                            <CalendarDayPeek
                                :events="visibleEvents"
                                :date="actualSelectedDate"
                                :focused-event-id="focusedCalendarId ?? ''"
                                @open="openPeekEvent"
                            />
                            <section
                                v-if="actualDayEvents.length > 0"
                                class="rounded-lg border border-border bg-muted/15 p-3"
                                data-testid="calendar-actual-day-detail"
                            >
                                <div
                                    class="mb-2 flex flex-wrap items-baseline justify-between gap-2"
                                >
                                    <h2 class="text-sm font-semibold">
                                        {{
                                            t("workspaceNav.calendarPage.actualDayTitle", {
                                                date: actualDayLabel,
                                            })
                                        }}
                                    </h2>
                                    <span class="text-xs text-muted-foreground">
                                        {{ actualDayEvents.length }}
                                    </span>
                                </div>
                                <div class="grid gap-2 xl:grid-cols-2">
                                    <CalendarEventCard
                                        v-for="event in actualDayEvents"
                                        :key="event.id"
                                        :event="event"
                                        :busy="eventBusy(event)"
                                    />
                                </div>
                            </section>
                        </div>
                        <div
                            v-else-if="actualLayout === 'week'"
                            class="min-w-0"
                            data-testid="calendar-actual-week-layout"
                        >
                            <CalendarWeekView
                                :events="visibleEvents"
                                :busy-blocks="visibleBusyBlocks"
                                :anchor="anchorDate"
                                @select="selectGridEventAt"
                            />
                            <div
                                v-if="selectedGridEvent"
                                class="mt-3"
                                data-testid="calendar-actual-grid-selected"
                            >
                                <CalendarEventCard
                                    :event="selectedGridEvent"
                                    :busy="eventBusy(selectedGridEvent)"
                                />
                            </div>
                        </div>
                        <div v-else class="flex flex-col gap-2">
                            <CalendarEventCard
                                v-for="event in visibleEvents"
                                :key="event.id"
                                :event="event"
                                :busy="eventBusy(event)"
                            />
                        </div>
                    </TabsContent>
                </Tabs>
            </div>
        </div>
    </main>
</template>
