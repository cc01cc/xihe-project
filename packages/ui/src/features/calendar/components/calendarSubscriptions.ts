import { computed, ref, type ComputedRef, type Ref } from "vue";
import type { LocationQueryRaw } from "vue-router";
import { request } from "../../../composables/api";
import type {
    CalendarEventRow,
    CalendarListEntry,
    CalendarStatus,
    CalendarTimeVisibility,
    CalendarViewKind,
    CalendarVisibilityProjection,
} from "./calendarTypes";
import type { CalendarDateWindow } from "./calendarTime";

export type CalendarSubscriptionGroup = "personal" | "agent" | "member";
export type CalendarMemberFilter = string[];

export interface CalendarSubscription {
    calendarId: string;
    name: string;
    ownerPrincipalKind: "human" | "agent";
    ownerPrincipalId: string;
    identity: {
        key: string;
        kind: "human" | "agent";
        id: string;
        label: string | null;
    };
    group: CalendarSubscriptionGroup;
    timeVisibility: CalendarTimeVisibility;
    writeEvents: boolean;
    defaultCalendar: boolean;
    visible: boolean;
}

export const CALENDAR_SUBSCRIPTION_GROUPS: readonly CalendarSubscriptionGroup[] = [
    "personal",
    "agent",
    "member",
];

const GROUP_BY_ACCESS: Record<CalendarListEntry["accessGroup"], CalendarSubscriptionGroup> = {
    mine: "personal",
    agent: "agent",
    member: "member",
};

const TIME_VISIBILITY_LABEL_KEYS: Record<CalendarTimeVisibility, string> = {
    none: "workspaceNav.calendarSidebar.visibility.none",
    busy_only: "workspaceNav.calendarSidebar.visibility.busy_only",
    time_title: "workspaceNav.calendarSidebar.visibility.time_title",
    full_details: "workspaceNav.calendarSidebar.visibility.full_details",
};

export function timeVisibilityOf(
    visibility: CalendarVisibilityProjection | null | undefined,
): CalendarTimeVisibility {
    const value = visibility?.timeVisibility;
    return value === "none" ||
        value === "busy_only" ||
        value === "time_title" ||
        value === "full_details"
        ? value
        : "busy_only";
}

export function timeVisibilityLabelKey(timeVisibility: CalendarTimeVisibility): string {
    return TIME_VISIBILITY_LABEL_KEYS[timeVisibility];
}

export function subscriptionsFromCalendars(
    calendars: readonly CalendarListEntry[],
    previous: readonly CalendarSubscription[] = [],
): CalendarSubscription[] {
    const visibleByCalendar = new Map(previous.map((row) => [row.calendarId, row.visible]));
    const rows: CalendarSubscription[] = calendars.map((calendar) => {
        const name = calendarSubscriptionName(calendar);
        return {
            calendarId: calendar.id,
            name,
            ownerPrincipalKind: calendar.ownerPrincipalKind,
            ownerPrincipalId: calendar.ownerPrincipalId,
            identity: {
                key: `${calendar.ownerPrincipalKind}:${calendar.ownerPrincipalId}`,
                kind: calendar.ownerPrincipalKind,
                id: calendar.ownerPrincipalId,
                label: name,
            },
            group: GROUP_BY_ACCESS[calendar.accessGroup],
            timeVisibility: timeVisibilityOf(calendar.effectiveVisibility),
            writeEvents: calendar.writeEvents,
            defaultCalendar: calendar.defaultCalendar,
            visible: visibleByCalendar.get(calendar.id) ?? true,
        };
    });
    return rows.sort(
        (left, right) =>
            CALENDAR_SUBSCRIPTION_GROUPS.indexOf(left.group) -
                CALENDAR_SUBSCRIPTION_GROUPS.indexOf(right.group) ||
            left.name.localeCompare(right.name) ||
            left.calendarId.localeCompare(right.calendarId),
    );
}

/**
 * Pre-V293 rows can still carry the generic seed names. The API only exposes the calendar name
 * (not a separate owner display name), so the client falls back to a short subject identifier
 * instead of rendering "human calendar" / "agent calendar" again.
 */
function calendarSubscriptionName(calendar: CalendarListEntry): string {
    const name = calendar.name?.trim() ?? "";
    if (name && name !== "human calendar" && name !== "agent calendar") return name;
    const kind = calendar.ownerPrincipalKind === "agent" ? "Agent" : "Human";
    return `${kind} ${calendar.ownerPrincipalId.slice(0, 8)}`;
}

export function visibleForSubscriptions(
    event: { calendarId?: string | null },
    subscriptions: readonly CalendarSubscription[],
): boolean {
    const calendarId = typeof event.calendarId === "string" ? event.calendarId.trim() : "";
    if (!calendarId) return false;
    return subscriptions.some(
        (subscription) => subscription.calendarId === calendarId && subscription.visible,
    );
}

export function memberOptions(
    subscriptions: readonly CalendarSubscription[],
): { principalId: string; label: string }[] {
    const seen = new Map<string, string>();
    for (const row of subscriptions) {
        if (row.group !== "member" || row.ownerPrincipalKind !== "human") continue;
        const current = seen.get(row.ownerPrincipalId);
        if (!current || row.name.localeCompare(current) < 0) {
            seen.set(row.ownerPrincipalId, row.name);
        }
    }
    return [...seen.entries()]
        .map(([principalId, label]) => ({ principalId, label }))
        .sort((left, right) => left.label.localeCompare(right.label));
}

export function visibleForMemberFilter(
    event: { ownerUserId: string },
    members: CalendarMemberFilter,
): boolean {
    return members.length === 0 || members.includes(event.ownerUserId);
}

export function parseMembersQuery(value: unknown): CalendarMemberFilter {
    if (typeof value !== "string") return [];
    const parts = value
        .split(",")
        .map((part) => part.trim())
        .filter((part) => part.length > 0);
    return [...new Set(parts)];
}

export function membersQueryValue(members: CalendarMemberFilter): string {
    return members.join(",");
}

export function subscriptionStorageKey(userId: string | null, workspaceId: string | null): string {
    return `xihe-calendar-subscriptions:${userId ?? "anonymous"}:${workspaceId ?? "workspace-less"}`;
}

export function cachedCalendarUserId(): string | null {
    if (typeof localStorage === "undefined") return null;
    try {
        const raw = localStorage.getItem("xihe-user");
        if (!raw) return null;
        const parsed = JSON.parse(raw) as { id?: unknown };
        return typeof parsed.id === "string" && parsed.id.trim() ? parsed.id : null;
    } catch {
        return null;
    }
}

export function loadSubscriptionVisibility(
    userId: string | null,
    workspaceId: string | null,
): Record<string, boolean> {
    if (typeof localStorage === "undefined") return {};
    try {
        const raw = localStorage.getItem(subscriptionStorageKey(userId, workspaceId));
        if (!raw) return {};
        const parsed = JSON.parse(raw) as unknown;
        if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) return {};
        return Object.fromEntries(
            Object.entries(parsed as Record<string, unknown>).filter(
                (entry): entry is [string, boolean] => typeof entry[1] === "boolean",
            ),
        );
    } catch {
        return {};
    }
}

export function saveSubscriptionVisibility(
    userId: string | null,
    workspaceId: string | null,
    visibility: Record<string, boolean>,
): void {
    if (typeof localStorage === "undefined") return;
    localStorage.setItem(subscriptionStorageKey(userId, workspaceId), JSON.stringify(visibility));
}

export function subscriptionsWithStoredVisibility(
    subscriptions: readonly CalendarSubscription[],
    stored: Record<string, boolean>,
): CalendarSubscription[] {
    return subscriptions.map((row) => ({
        ...row,
        visible: stored[row.calendarId] ?? row.visible,
    }));
}

export async function requestCalendars(
    headers: Record<string, string> | undefined,
): Promise<CalendarListEntry[]> {
    const response = await request<{ calendars: CalendarListEntry[] }>("/calendar/calendars", {
        headers,
    });
    return Array.isArray(response.calendars) ? response.calendars : [];
}

export async function requestCalendarEvents(input: {
    view: CalendarViewKind;
    window: CalendarDateWindow;
    workspaceId: string;
    headers: Record<string, string> | undefined;
}): Promise<CalendarEventRow[]> {
    const { view, window, workspaceId, headers } = input;
    const query = new URLSearchParams({
        view,
        from: window.from,
        to: window.to,
    });
    if (workspaceId) query.set("workspaceId", workspaceId);
    const response = await request<{ events: CalendarEventRow[] }>(
        `/calendar/events?${query.toString()}`,
        { headers },
    );
    return Array.isArray(response.events) ? response.events : [];
}

export type CalendarSurfaceLoad =
    | { ok: true; calendars: CalendarListEntry[]; events: CalendarEventRow[] }
    | { ok: false; source: "calendars" | "events"; cause: unknown };

export async function loadCalendarSurface(
    headers: Record<string, string> | undefined,
    loadEvents: () => Promise<CalendarEventRow[]>,
): Promise<CalendarSurfaceLoad> {
    const [calendars, events] = await Promise.allSettled([requestCalendars(headers), loadEvents()]);
    if (calendars.status === "rejected") {
        return { ok: false, source: "calendars", cause: calendars.reason };
    }
    if (events.status === "rejected") {
        return { ok: false, source: "events", cause: events.reason };
    }
    return { ok: true, calendars: calendars.value, events: events.value };
}

export function filterCalendarEvents(input: {
    events: readonly CalendarEventRow[];
    subscriptions: readonly CalendarSubscription[];
    members: CalendarMemberFilter;
    statuses: readonly CalendarStatus[];
}): CalendarEventRow[] {
    const { events, subscriptions, members, statuses } = input;
    const visible = filterVisibleEvents(events, subscriptions);
    return events.filter(
        (event) =>
            visible.includes(event) &&
            visibleForMemberFilter(event, members) &&
            (statuses.length === 0 || statuses.includes(event.status)),
    );
}

function filterVisibleEvents(
    events: readonly CalendarEventRow[],
    subscriptions: readonly CalendarSubscription[],
): CalendarEventRow[] {
    return events.filter((event) => visibleForSubscriptions(event, subscriptions));
}

interface CalendarSubscriptionControllerOptions {
    query: () => LocationQueryRaw;
    replaceQuery: (query: LocationQueryRaw) => void;
    userId: () => string | null;
    workspaceId: () => string | null;
}

export function createCalendarSubscriptionController(
    options: CalendarSubscriptionControllerOptions,
): {
    subscriptions: Ref<CalendarSubscription[]>;
    memberFilter: Ref<CalendarMemberFilter>;
    selectedCalendarId: Ref<string>;
    memberOptions: ComputedRef<{ principalId: string; label: string }[]>;
    hydrate: (
        calendars: readonly CalendarListEntry[],
        events: readonly CalendarEventRow[],
    ) => { missingCalendarId: boolean };
    toggleSubscription: (calendarId: string) => void;
    toggleMember: (principalId: string) => void;
} {
    const subscriptions = ref<CalendarSubscription[]>([]);
    const memberFilter = ref<CalendarMemberFilter>(parseMembersQuery(options.query().members));
    const selectedCalendarId = ref("");
    const memberChoices = computed(() => memberOptions(subscriptions.value));

    function persist(): void {
        saveSubscriptionVisibility(
            options.userId(),
            options.workspaceId(),
            Object.fromEntries(
                subscriptions.value.map((subscription) => [
                    subscription.calendarId,
                    subscription.visible,
                ]),
            ),
        );
    }

    function hydrate(
        calendars: readonly CalendarListEntry[],
        events: readonly CalendarEventRow[],
    ): { missingCalendarId: boolean } {
        const next = subscriptionsWithStoredVisibility(
            subscriptionsFromCalendars(calendars, subscriptions.value),
            loadSubscriptionVisibility(options.userId(), options.workspaceId()),
        );
        subscriptions.value = next;
        if (!selectedCalendarId.value) {
            const writable = next.filter((row) => row.writeEvents);
            selectedCalendarId.value =
                writable.find((row) => row.defaultCalendar)?.calendarId ??
                writable[0]?.calendarId ??
                "";
        }
        return { missingCalendarId: events.some((event) => !event.calendarId) };
    }

    function toggleSubscription(calendarId: string): void {
        const subscription = subscriptions.value.find((item) => item.calendarId === calendarId);
        if (subscription) subscription.visible = !subscription.visible;
        persist();
    }

    function toggleMember(principalId: string): void {
        const next = memberFilter.value.includes(principalId)
            ? memberFilter.value.filter((item) => item !== principalId)
            : [...memberFilter.value, principalId];
        memberFilter.value = next;
        const query = { ...options.query() };
        const value = membersQueryValue(next);
        if (value) query.members = value;
        else delete query.members;
        options.replaceQuery(query);
    }

    return {
        subscriptions,
        memberFilter,
        selectedCalendarId,
        memberOptions: memberChoices,
        hydrate,
        toggleSubscription,
        toggleMember,
    };
}
