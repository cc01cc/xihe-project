<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useI18n } from "vue-i18n";
import { CalendarDays, RefreshCw } from "@lucide/vue";
import LoadingSurface from "@/components/LoadingSurface.vue";
import { request, workspaceHeaders } from "../../../composables/api";
import { Button } from "../../../components/ui/button";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "../../../components/ui/empty";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "../../../components/ui/tabs";
import {
    presentCauseError,
    presentLocalError,
    type ErrorPresentation,
} from "../../../lib/errorMessages";
import CalendarEventCard from "../components/CalendarEventCard.vue";
import CalendarEventForm from "../components/CalendarEventForm.vue";
import CalendarEventList from "../components/CalendarEventList.vue";
import CalendarDayPeek from "../components/CalendarDayPeek.vue";
import CalendarLayoutSwitcher from "../components/CalendarLayoutSwitcher.vue";
import CalendarLoadError from "../components/CalendarLoadError.vue";
import CalendarMonthView from "../components/CalendarMonthView.vue";
import CalendarPeriodControls from "../components/CalendarPeriodControls.vue";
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
    parseStatusQuery,
    statusQueryValue,
} from "../components/calendarIdentity";
import {
    cachedCalendarUserId,
    createCalendarSubscriptionController,
    filterCalendarEvents,
    loadCalendarSurface,
    requestCalendarEvents,
} from "../components/calendarSubscriptions";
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
const subscriptionState = createCalendarSubscriptionController({
    query: () => route.query,
    replaceQuery: (query) => {
        void router.replace({ query });
    },
    userId: cachedCalendarUserId,
    workspaceId: () => workspaceId.value || null,
});
const { subscriptions, memberFilter, selectedCalendarId, memberOptions } = subscriptionState;
let loadSequence = 0;
let busySequence = 0;
const focusTarget = computed(() => parseFocusTarget(route.query));
const focusedCalendarId = computed(() => focusIdFor(focusTarget.value, "calendar"));

const visibleEvents = computed(() =>
    filterCalendarEvents({
        events: events.value,
        subscriptions: subscriptions.value,
        members: memberFilter.value,
        statuses: statusFilter.value,
    }),
);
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
    requestEvents: (view, window) =>
        requestCalendarEvents({ view, window, workspaceId: workspaceId.value, headers: headers() }),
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
        const surface = await loadCalendarSurface(headers(), () =>
            requestCalendarEvents({
                view,
                window: windowFor(view),
                workspaceId: workspaceId.value,
                headers: headers(),
            }),
        );
        if (sequence !== loadSequence) return;
        if (!surface.ok) {
            events.value = [];
            subscriptions.value = [];
            error.value = presentCauseError(
                t,
                surface.cause,
                t(
                    surface.source === "calendars"
                        ? "workspaceNav.calendarPage.calendarsLoadFailed"
                        : "workspaceNav.calendarPage.loadFailed",
                ),
            );
            return;
        }
        if (subscriptionState.hydrate(surface.calendars, surface.events).missingCalendarId) {
            events.value = [];
            error.value = presentLocalError(t("workspaceNav.calendarPage.eventCalendarMissing"));
            return;
        }
        events.value = surface.events;
        calendarFocus.applyLoaded(surface.events);
        syncActualSelection();
        if (!events.value.some((event) => event.id === selectedGridEventId.value))
            selectedGridEventId.value = "";
    } catch (cause) {
        if (sequence !== loadSequence) return;
        events.value = [];
        subscriptions.value = [];
        error.value = presentCauseError(t, cause, t("workspaceNav.calendarPage.loadFailed"));
    } finally {
        if (sequence === loadSequence) loading.value = false;
    }
}

function toggleSubscription(calendarId: string): void {
    subscriptionState.toggleSubscription(calendarId);
}

function toggleMember(principalId: string): void {
    subscriptionState.toggleMember(principalId);
}

function commitStatus(next: CalendarStatus[]): void {
    statusFilter.value = next;
    const query = { ...route.query };
    const value = statusQueryValue(statusFilter.value);
    if (value) query.status = value;
    else delete query.status;
    void router.replace({ query });
}

function toggleStatus(status: string): void {
    const typed = status as CalendarStatus;
    commitStatus(
        statusFilter.value.includes(typed)
            ? statusFilter.value.filter((item) => item !== typed)
            : [...statusFilter.value, typed],
    );
}

function toggleProposedOnly(): void {
    commitStatus(statusFilter.value.includes("proposed") ? [] : ["proposed"]);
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
                ...input,
                workspaceId: workspaceId.value || null,
                calendarId: selectedCalendarId.value || null,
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
    if (!focusedId) calendarFocus.reset();
    else await calendarFocus.resolve();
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
        class="flex h-full min-h-0 flex-col gap-3 overflow-y-auto p-3 sm:gap-4 sm:p-6"
        data-testid="calendar-page"
        :data-compact="compactCalendarViewport ? 'true' : 'false'"
    >
        <header class="flex flex-wrap items-start justify-between gap-2">
            <div class="min-w-0">
                <h1 class="flex items-center gap-2 text-lg font-semibold">
                    <CalendarDays class="size-5 text-muted-foreground" aria-hidden="true" />
                    {{ t("workspaceNav.calendarPage.title") }}
                </h1>
                <p class="mt-1 hidden max-w-3xl text-sm text-muted-foreground sm:block">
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
                :members="memberFilter"
                :member-options="memberOptions"
                v-model:selected-calendar-id="selectedCalendarId"
                @select-date="selectDate"
                @new-event="openForm"
                @toggle-member="toggleMember"
                :new-event-label="
                    activeView === 'actual'
                        ? t('workspaceNav.calendarPage.addActual')
                        : t('workspaceNav.calendarPage.addSchedule')
                "
                @toggle-subscription="toggleSubscription"
            />

            <div class="min-w-0">
                <CalendarLoadError v-if="error" :error="error" @retry="load" />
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
                                :model-value="scheduleLayout"
                                :label="t('workspaceNav.calendarPage.layoutLabel')"
                                test-id-prefix="calendar-layout"
                                @update:model-value="selectLayout"
                            />
                            <CalendarPeriodControls
                                v-if="scheduleLayout !== 'list'"
                                :label="layoutLabel"
                                @previous="shiftPeriod(-1)"
                                @next="shiftPeriod(1)"
                                @today="jumpToToday"
                            />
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
                                :busy-blocks="busyBlocks"
                                :anchor="anchorDate"
                                @select="selectGridEventAt"
                            />
                        </div>
                        <CalendarMonthView
                            v-else-if="scheduleLayout === 'month'"
                            :events="visibleEvents"
                            :anchor="anchorDate"
                            :selected-key="selectedGridKey"
                            :compact="compactCalendarViewport"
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
                                :model-value="actualLayout"
                                :label="t('workspaceNav.calendarPage.actualLayoutLabel')"
                                test-id-prefix="calendar-actual-layout"
                                @update:model-value="selectActualLayout"
                            />
                            <CalendarPeriodControls
                                v-if="actualLayout === 'month'"
                                prefix="calendar-actual"
                                :label="layoutLabel"
                                @previous="shiftPeriod(-1)"
                                @next="shiftPeriod(1)"
                                @today="jumpToToday"
                            />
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
                                :compact="compactCalendarViewport"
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
                                :busy-blocks="busyBlocks"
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
