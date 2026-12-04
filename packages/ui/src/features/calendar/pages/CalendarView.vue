<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useI18n } from "vue-i18n";
import { CalendarDays, ChevronLeft, ChevronRight, RefreshCw } from "@lucide/vue";
import LoadingSurface from "@/components/LoadingSurface.vue";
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
import CalendarEventList from "../components/CalendarEventList.vue";
import CalendarDayPeek from "../components/CalendarDayPeek.vue";
import CalendarLayoutSwitcher from "../components/CalendarLayoutSwitcher.vue";
import CalendarMonthView from "../components/CalendarMonthView.vue";
import CalendarSidebar from "../components/CalendarSidebar.vue";
import CalendarWeekView from "../components/CalendarWeekView.vue";
import {
    type CalendarBusyBlock,
    type CalendarEventInput,
    type CalendarEventRow,
    type CalendarStatus,
    type CalendarViewKind,
} from "../components/calendarTypes";
import {
    CALENDAR_STATUSES,
    CALENDAR_STATUS_LABEL_KEYS,
    mergeCalendarSubscriptions,
    parseStatusQuery,
    statusQueryValue,
    visibleForSubscriptions,
    type CalendarSubscription,
} from "../components/calendarIdentity";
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
import { useCalendarFocus } from "./useCalendarFocus";

function startsCompactViewport(): boolean {
    if (typeof window === "undefined") return false;
    if (typeof window.matchMedia === "function") {
        return window.matchMedia("(max-width: 1023px)").matches;
    }
    return window.innerWidth < 1024;
}

const route = useRoute();
const router = useRouter();
const { t, locale } = useI18n();
const compactCalendarViewport = startsCompactViewport();
const workspaceId = computed(() => String(route.query.workspaceId ?? "").trim());
const activeView = ref<CalendarViewKind>("schedule");
const scheduleLayout = ref<CalendarScheduleLayout>(compactCalendarViewport ? "list" : "month");
const actualLayout = ref<CalendarScheduleLayout>(compactCalendarViewport ? "list" : "month");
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
const busyEventId = computed(() => actionBusy.value.split(":")[0] ?? "");
const actionError = ref("");
const selectedGridEventId = ref("");
const busyBlocks = ref<CalendarBusyBlock[]>([]);
const busyLoading = ref(false);
const busyError = ref("");
const statusFilter = ref<CalendarStatus[]>(parseStatusQuery(route.query.status));
const subscriptions = ref<CalendarSubscription[]>([]);
let loadSequence = 0;
let busySequence = 0;
const focusTarget = computed(() => parseFocusTarget(route.query));
const focusedCalendarId = computed(() => focusIdFor(focusTarget.value, "calendar"));

const visibleEvents = computed(() =>
    events.value.filter(
        (event) =>
            visibleForSubscriptions(event, subscriptions.value) &&
            (statusFilter.value.length === 0 || statusFilter.value.includes(event.status)),
    ),
);
const visibleBusyBlocks = computed(() => busyBlocks.value);

function initialAnchorDate(): Date {
    const requested = String(route.query.anchor ?? "").trim();
    const parsed = requested ? new Date(`${requested}T00:00:00`) : null;
    return parsed && !Number.isNaN(parsed.getTime()) ? parsed : new Date();
}

function windowFor(view: CalendarViewKind): CalendarDateWindow {
    const anchor = anchorDate.value;
    if (view === "actual") {
        if (actualLayout.value === "month") return monthLoadWindow(anchorDate.value);
        if (actualLayout.value === "week") return weekLoadWindow(anchorDate.value);
        const from = new Date(anchor);
        from.setDate(from.getDate() - 30);
        const to = new Date(anchor);
        to.setDate(to.getDate() + 1);
        return {
            from: from.toISOString(),
            to: to.toISOString(),
        };
    }
    if (scheduleLayout.value === "week") return weekLoadWindow(anchorDate.value);
    if (scheduleLayout.value === "month") return monthLoadWindow(anchorDate.value);
    const from = new Date(anchor);
    from.setDate(from.getDate() - 1);
    const to = new Date(anchor);
    to.setDate(to.getDate() + 30);
    return {
        from: from.toISOString(),
        to: to.toISOString(),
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

const actualSelectedKey = computed(() => calendarDayKey(actualSelectedDate.value));
const selectedGridKey = computed(() => calendarDayKey(anchorDate.value));
const actualDayEvents = computed(() => {
    const layout = buildCalendarDayLayout(visibleEvents.value, actualSelectedDate.value);
    const unique = new Map<string, CalendarEventRow>();
    for (const segment of layout?.segments ?? []) unique.set(segment.event.id, segment.event);
    return [...unique.values()];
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
        const eventTime = new Date(event.startsAt).getTime();
        if (!Number.isFinite(eventTime)) continue;
        const currentTime = current ? new Date(current.startsAt).getTime() : null;
        if (!current || currentTime === null || eventTime < currentTime) {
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

async function requestCalendarEvents(
    view: CalendarViewKind,
    window: CalendarDateWindow,
): Promise<CalendarEventRow[]> {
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
    return Array.isArray(response.events) ? response.events : [];
}

const calendarFocus = useCalendarFocus({
    compactViewport: compactCalendarViewport,
    focusedId: focusedCalendarId,
    events,
    anchorDate,
    actualSelectedDate,
    selectedGridEventId,
    subscriptions,
    activeView,
    scheduleLayout,
    actualLayout,
    requestEvents: requestCalendarEvents,
});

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

function headers(): Record<string, string> | undefined {
    return workspaceId.value ? workspaceHeaders(workspaceId.value) : undefined;
}

async function load(): Promise<void> {
    const sequence = ++loadSequence;
    loading.value = true;
    error.value = null;
    actionError.value = "";
    try {
        await calendarFocus.resolve();
        if (sequence !== loadSequence) return;
        const view = activeView.value;
        const loaded = await requestCalendarEvents(view, windowFor(view));
        if (sequence !== loadSequence) return;
        events.value = loaded;
        subscriptions.value = mergeCalendarSubscriptions(subscriptions.value, loaded);
        calendarFocus.applyLoaded(loaded);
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

function toggleSubscription(key: string): void {
    const subscription = subscriptions.value.find((item) => item.identity.key === key);
    if (subscription) subscription.visible = !subscription.visible;
}

function toggleStatus(status: string): void {
    const typed = status as CalendarStatus;
    const next = statusFilter.value.includes(typed)
        ? statusFilter.value.filter((item) => item !== typed)
        : [...statusFilter.value, typed];
    statusFilter.value = next;
    const query = { ...route.query };
    const value = statusQueryValue(next);
    if (value) query.status = value;
    else delete query.status;
    void router.replace({ query });
}

function toggleProposedOnly(): void {
    statusFilter.value = statusFilter.value.includes("proposed") ? [] : ["proposed"];
    const query = { ...route.query };
    const value = statusQueryValue(statusFilter.value);
    if (value) query.status = value;
    else delete query.status;
    void router.replace({ query });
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

watch(focusedCalendarId, async (focusedId, previousId) => {
    if (focusedId === previousId) return;
    selectedGridEventId.value = "";
    if (!focusedId) {
        calendarFocus.reset();
        return;
    }
    await calendarFocus.resolve();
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
                :subscriptions="subscriptions"
                @select-date="selectDate"
                @new-event="openForm"
                :new-event-label="
                    activeView === 'actual'
                        ? t('workspaceNav.calendarPage.addActual')
                        : t('workspaceNav.calendarPage.addSchedule')
                "
                @toggle-subscription="toggleSubscription"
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
                    <div
                        class="mt-2 flex flex-wrap items-center gap-1.5"
                        role="group"
                        :aria-label="t('workspaceNav.calendarPage.filters.statusLabel')"
                        data-testid="calendar-status-filter"
                    >
                        <span class="text-xs text-muted-foreground">
                            {{ t("workspaceNav.calendarPage.filters.statusLabel") }}
                        </span>
                        <button
                            v-for="status in CALENDAR_STATUSES"
                            :key="status"
                            type="button"
                            class="rounded border px-1.5 py-0.5 text-[11px] transition-colors focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                            :class="
                                statusFilter.includes(status)
                                    ? 'border-selected-indicator bg-selected-bg text-selected-fg'
                                    : 'border-border text-muted-foreground hover:bg-muted'
                            "
                            :aria-pressed="statusFilter.includes(status)"
                            :data-testid="`calendar-status-${status}`"
                            @click="toggleStatus(status)"
                        >
                            {{ t(CALENDAR_STATUS_LABEL_KEYS[status]) }}
                        </button>
                        <button
                            type="button"
                            class="rounded border border-border px-1.5 py-0.5 text-[11px] text-muted-foreground transition-colors hover:bg-muted focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
                            :class="
                                statusFilter.length === 1 && statusFilter[0] === 'proposed'
                                    ? 'border-selected-indicator bg-selected-bg text-selected-fg'
                                    : ''
                            "
                            :aria-pressed="
                                statusFilter.length === 1 && statusFilter[0] === 'proposed'
                            "
                            data-testid="calendar-status-proposed-only"
                            @click="toggleProposedOnly"
                        >
                            {{ t("workspaceNav.calendarPage.filters.proposedOnly") }}
                        </button>
                    </div>
                    <TabsContent value="schedule" class="mt-3">
                        <div class="mb-3 flex min-w-0 flex-wrap items-center justify-between gap-2">
                            <CalendarLayoutSwitcher
                                v-if="!compactCalendarViewport"
                                :model-value="scheduleLayout"
                                :label="t('workspaceNav.calendarPage.layoutLabel')"
                                test-id-prefix="calendar-layout"
                                @update:model-value="selectLayout"
                            />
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

                        <LoadingSurface
                            v-if="loading"
                            compact
                            :rows="2"
                            :label="loadingLabel"
                            testid="calendar-loading"
                        />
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
                            @open="selectGridEventAt"
                        />
                        <CalendarDayPeek
                            v-if="scheduleLayout === 'month'"
                            class="mt-2"
                            :events="visibleEvents"
                            :date="anchorDate"
                            :focused-event-id="selectedGridEventId"
                            @open="openPeekEvent"
                        />
                        <CalendarEventList
                            v-else
                            :events="visibleEvents"
                            :highlighted-id="selectedGridEventId"
                            :busy-id="busyEventId"
                            :test-id="
                                compactCalendarViewport
                                    ? 'calendar-mobile-agenda'
                                    : 'calendar-schedule-list'
                            "
                            @accept="patchEvent($event, 'accept')"
                            @decline="patchEvent($event, 'decline')"
                            @cancel="patchEvent($event, 'cancel')"
                            @reschedule="reschedule"
                        />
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
                            <CalendarLayoutSwitcher
                                v-if="!compactCalendarViewport"
                                :model-value="actualLayout"
                                :label="t('workspaceNav.calendarPage.actualLayoutLabel')"
                                test-id-prefix="calendar-actual-layout"
                                @update:model-value="selectActualLayout"
                            />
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
                        <LoadingSurface
                            v-if="loading"
                            compact
                            :rows="2"
                            :label="loadingLabel"
                            testid="calendar-actual-loading"
                        />
                        <div
                            v-if="actualLayout === 'month'"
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
                                @open="selectGridEventAt"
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
                                mode="actual"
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
                        <template v-else>
                            <Empty
                                v-if="visibleEvents.length === 0"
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
                            <CalendarEventList
                                v-else
                                :events="visibleEvents"
                                :highlighted-id="selectedGridEventId"
                                :busy-id="busyEventId"
                                :test-id="
                                    compactCalendarViewport
                                        ? 'calendar-mobile-actual-agenda'
                                        : 'calendar-actual-list'
                                "
                            />
                        </template>
                    </TabsContent>
                </Tabs>
            </div>
        </div>
    </main>
</template>
