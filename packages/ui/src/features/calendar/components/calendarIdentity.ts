import type { CalendarActualSource, CalendarEventRow, CalendarStatus } from "./calendarTypes";

export type CalendarIdentityKind = "human" | "agent";

export interface CalendarIdentity {
    key: string;
    kind: CalendarIdentityKind;
    id: string;
    label: string | null;
}

export interface CalendarStatusStyle {
    badgeClass: string;
    chipClass: string;
    mark: string;
}

export const CALENDAR_STATUSES: readonly CalendarStatus[] = [
    "proposed",
    "accepted",
    "declined",
    "cancelled",
    "confirmed",
];

export const CALENDAR_STATUS_LABEL_KEYS: Record<CalendarStatus, string> = {
    proposed: "workspaceNav.calendarPage.status.proposed",
    accepted: "workspaceNav.calendarPage.status.accepted",
    declined: "workspaceNav.calendarPage.status.declined",
    cancelled: "workspaceNav.calendarPage.status.cancelled",
    confirmed: "workspaceNav.calendarPage.status.confirmed",
};

export const ACTUAL_SOURCE_ICON: Record<CalendarActualSource, string> = {
    human_confirmed: "✓",
    agent_reported: "↗",
    linked_run: "🔗",
    system_observed: "⚙",
};

const IDENTITY_COLORS = [
    "sky",
    "emerald",
    "amber",
    "violet",
    "rose",
    "cyan",
    "lime",
    "orange",
] as const;

type IdentityColor = (typeof IDENTITY_COLORS)[number];

const COLOR_MAP: Record<IdentityColor, { dot: string; chip: string; accent: string }> = {
    sky: {
        dot: "bg-sky-500",
        chip: "border-sky-500/40 bg-sky-500/10 text-sky-900 dark:text-sky-100",
        accent: "border-l-sky-500",
    },
    emerald: {
        dot: "bg-emerald-500",
        chip: "border-emerald-500/40 bg-emerald-500/10 text-emerald-900 dark:text-emerald-100",
        accent: "border-l-emerald-500",
    },
    amber: {
        dot: "bg-amber-500",
        chip: "border-amber-500/40 bg-amber-500/10 text-amber-900 dark:text-amber-100",
        accent: "border-l-amber-500",
    },
    violet: {
        dot: "bg-violet-500",
        chip: "border-violet-500/40 bg-violet-500/10 text-violet-900 dark:text-violet-100",
        accent: "border-l-violet-500",
    },
    rose: {
        dot: "bg-rose-500",
        chip: "border-rose-500/40 bg-rose-500/10 text-rose-900 dark:text-rose-100",
        accent: "border-l-rose-500",
    },
    cyan: {
        dot: "bg-cyan-500",
        chip: "border-cyan-500/40 bg-cyan-500/10 text-cyan-900 dark:text-cyan-100",
        accent: "border-l-cyan-500",
    },
    lime: {
        dot: "bg-lime-500",
        chip: "border-lime-500/40 bg-lime-500/10 text-lime-900 dark:text-lime-100",
        accent: "border-l-lime-500",
    },
    orange: {
        dot: "bg-orange-500",
        chip: "border-orange-500/40 bg-orange-500/10 text-orange-900 dark:text-orange-100",
        accent: "border-l-orange-500",
    },
};

function hashIdentity(value: string): number {
    let hash = 0;
    for (let index = 0; index < value.length; index += 1) {
        hash = (hash * 31 + value.charCodeAt(index)) >>> 0;
    }
    return hash;
}

function identityColor(key: string): IdentityColor {
    return IDENTITY_COLORS[hashIdentity(key) % IDENTITY_COLORS.length]!;
}

/**
 * Identity key fallback while CP has not shipped `calendarId` / calendar identity:
 * use the event's owning/creating principal, never the event id. A human-owned
 * event stays on its owner's calendar even when an Agent participant attends.
 */
export function calendarIdentityOf(event: CalendarEventRow): CalendarIdentity {
    const kind: CalendarIdentityKind = event.creatorType === "agent" ? "agent" : "human";
    const id =
        kind === "agent"
            ? (event.createdByAgentPrincipalId ?? event.ownerUserId)
            : event.ownerUserId;
    const label = event.participants.find((item) => item.id === id)?.label ?? null;
    return {
        key: `${kind}:${id}`,
        kind,
        id,
        label: label && label !== "owner" ? label : null,
    };
}

export function identityDotClass(identity: CalendarIdentity): string {
    return COLOR_MAP[identityColor(identity.key)].dot;
}

export function identityChipClass(identity: CalendarIdentity): string {
    return COLOR_MAP[identityColor(identity.key)].chip;
}

export function identityAccentClass(identity: CalendarIdentity): string {
    return COLOR_MAP[identityColor(identity.key)].accent;
}

export type CalendarSubscriptionGroup = "personal" | "agent" | "member";

export interface CalendarSubscription {
    identity: CalendarIdentity;
    group: CalendarSubscriptionGroup;
    visible: boolean;
}

export const CALENDAR_SUBSCRIPTION_GROUPS: readonly CalendarSubscriptionGroup[] = [
    "personal",
    "agent",
    "member",
];

/**
 * Group fallback only. CP has not yet exposed calendars / Agent ownership:
 * "personal" therefore means an event whose calendar owner is human. The
 * "member" group is intentionally empty until CP exposes per-member calendars;
 * we do not invent rows from participants. This is not final identity data and
 * must be replaced by CP `calendarId` when available.
 */
export function calendarSubscriptions(events: CalendarEventRow[]): CalendarSubscription[] {
    const seen = new Map<string, CalendarSubscription>();
    for (const event of events) {
        const identity = calendarIdentityOf(event);
        const group = subscriptionGroupOf(event, identity);
        const current = seen.get(identity.key);
        if (current) {
            if (group === "personal") current.group = group;
            continue;
        }
        seen.set(identity.key, { identity, group, visible: true });
    }
    const rank: Record<CalendarSubscriptionGroup, number> = {
        personal: 0,
        agent: 1,
        member: 2,
    };
    return [...seen.values()].sort(
        (left, right) =>
            rank[left.group] - rank[right.group] ||
            left.identity.key.localeCompare(right.identity.key),
    );
}

export function mergeCalendarSubscriptions(
    current: CalendarSubscription[],
    events: CalendarEventRow[],
): CalendarSubscription[] {
    const visibleByKey = new Map(
        current.map((subscription) => [subscription.identity.key, subscription.visible] as const),
    );
    return calendarSubscriptions(events).map((subscription) => {
        subscription.visible = visibleByKey.get(subscription.identity.key) ?? subscription.visible;
        return subscription;
    });
}

export function visibleForSubscriptions(
    event: CalendarEventRow,
    subscriptions: CalendarSubscription[],
): boolean {
    const key = calendarIdentityOf(event).key;
    return subscriptions.some(
        (subscription) => subscription.identity.key === key && subscription.visible,
    );
}

function subscriptionGroupOf(
    event: CalendarEventRow,
    identity: CalendarIdentity,
): CalendarSubscriptionGroup {
    if (identity.kind === "agent") return "agent";
    void event;
    return "personal";
}

export function calendarStatusStyle(status: CalendarStatus): CalendarStatusStyle {
    const badgeClass =
        "inline-flex shrink-0 items-center rounded border border-border bg-card px-1.5 py-0.5 text-[10px] font-medium text-muted-foreground";
    if (status === "proposed") {
        return {
            badgeClass,
            chipClass: "border-dashed",
            mark: "",
        };
    }
    if (status === "declined" || status === "cancelled") {
        return {
            badgeClass,
            chipClass: "opacity-70 line-through",
            mark: "",
        };
    }
    if (status === "confirmed") {
        return {
            badgeClass,
            chipClass: "",
            mark: "—",
        };
    }
    return {
        badgeClass,
        chipClass: "",
        mark: "",
    };
}

export function sourceIcon(source: CalendarActualSource | null): string {
    return source ? ACTUAL_SOURCE_ICON[source] : "";
}

export function parseStatusQuery(value: unknown): CalendarStatus[] {
    if (typeof value !== "string") return [];
    const parts = value
        .split(",")
        .map((part) => part.trim())
        .filter((part): part is CalendarStatus =>
            (CALENDAR_STATUSES as readonly string[]).includes(part),
        );
    return [...new Set(parts)];
}

export function statusQueryValue(statuses: CalendarStatus[]): string {
    return statuses.join(",");
}
