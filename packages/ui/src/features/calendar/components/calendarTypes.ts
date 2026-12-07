export type CalendarViewKind = "schedule" | "actual";
export type CalendarStatus = "proposed" | "accepted" | "declined" | "cancelled" | "confirmed";
export type CalendarActualSource =
    | "human_confirmed"
    | "agent_reported"
    | "linked_run"
    | "system_observed";
export type CalendarAvailability = "free" | "busy" | "tentative";
export type CalendarDisturbance = "silent" | "async" | "urgent" | "live";
export type CalendarAgentQuestionPolicy = "allowed" | "async_only" | "blocked";
export type CalendarVisibility = "private" | "workspace";
export type CalendarTimeVisibility = "none" | "busy_only" | "time_title" | "full_details";

export interface CalendarVisibilityProjection {
    timeVisibility: CalendarTimeVisibility;
    details?: {
        title?: boolean;
        description?: boolean;
        participants?: boolean;
        refs?: boolean;
        conclusion?: boolean;
    };
    management?: {
        readDetails?: boolean;
        writeEvents?: boolean;
        manage?: boolean;
        cancel?: boolean;
    };
    audiences?: string[];
    explicitPrincipals?: string[];
}

export interface CalendarListEntry {
    id: string;
    name: string;
    ownerPrincipalKind: "human" | "agent";
    ownerPrincipalId: string;
    workspaceId: string | null;
    accessGroup: "mine" | "agent" | "member";
    effectiveVisibility: CalendarVisibilityProjection;
    writeEvents: boolean;
    defaultCalendar: boolean;
    status?: "active" | "archived";
}

export interface CalendarParticipant {
    type: "human" | "agent";
    id: string;
    label: string | null;
}

export interface CalendarRef {
    type: string;
    id: string;
}

export interface CalendarEventRow {
    id: string;
    workspaceId: string | null;
    calendarId?: string;
    ownerUserId: string;
    creatorType: "human" | "agent";
    createdByUserId: string | null;
    createdByAgentPrincipalId: string | null;
    view: CalendarViewKind;
    status: CalendarStatus;
    title: string;
    description: string | null;
    startsAt: string;
    endsAt: string;
    timezone: string;
    availability: CalendarAvailability;
    disturbance: CalendarDisturbance;
    agentQuestionPolicy: CalendarAgentQuestionPolicy;
    visibility: CalendarVisibility;
    effectiveVisibility?: CalendarVisibilityProjection;
    occurrenceKey: string;
    participants: CalendarParticipant[];
    refs: CalendarRef[];
    scheduledTaskId: string | null;
    linkedRunId: string | null;
    conclusion: string | null;
    actualSource: CalendarActualSource | null;
    confirmedByUserId: string | null;
    confirmedAt: string | null;
    preparationEnabled: boolean;
    revision: number;
    createdAt: string;
    updatedAt: string;
}

export interface CalendarEventInput {
    calendarId?: string | null;
    view: CalendarViewKind;
    title: string;
    description: string | null;
    startsAt: string;
    endsAt: string;
    timezone: string;
    availability: CalendarAvailability;
    disturbance: CalendarDisturbance;
    agentQuestionPolicy: CalendarAgentQuestionPolicy;
    visibility: CalendarVisibility;
    occurrenceKey: string | null;
    scheduledTaskId: string | null;
    linkedRunId: string | null;
    participants: CalendarParticipant[];
    refs: CalendarRef[];
    conclusion: string | null;
    preparationEnabled: boolean;
}

export interface CalendarBusyBlock {
    ownerUserId: string;
    startsAt: string;
    endsAt: string;
    availability: CalendarAvailability;
    masked: boolean;
}

export const AVAILABILITY_LABEL_KEYS: Record<CalendarAvailability, string> = {
    free: "workspaceNav.calendarPage.availability.free",
    busy: "workspaceNav.calendarPage.availability.busy",
    tentative: "workspaceNav.calendarPage.availability.tentative",
};

export const DISTURBANCE_LABEL_KEYS: Record<CalendarDisturbance, string> = {
    silent: "workspaceNav.calendarPage.disturbance.silent",
    async: "workspaceNav.calendarPage.disturbance.async",
    urgent: "workspaceNav.calendarPage.disturbance.urgent",
    live: "workspaceNav.calendarPage.disturbance.live",
};

export const QUESTION_POLICY_LABEL_KEYS: Record<CalendarAgentQuestionPolicy, string> = {
    allowed: "workspaceNav.calendarPage.questionPolicy.allowed",
    async_only: "workspaceNav.calendarPage.questionPolicy.async_only",
    blocked: "workspaceNav.calendarPage.questionPolicy.blocked",
};

export const STATUS_LABEL_KEYS: Record<CalendarStatus, string> = {
    proposed: "workspaceNav.calendarPage.status.proposed",
    accepted: "workspaceNav.calendarPage.status.accepted",
    declined: "workspaceNav.calendarPage.status.declined",
    cancelled: "workspaceNav.calendarPage.status.cancelled",
    confirmed: "workspaceNav.calendarPage.status.confirmed",
};

export const ACTUAL_SOURCE_LABEL_KEYS: Record<CalendarActualSource, string> = {
    human_confirmed: "workspaceNav.calendarPage.event.actualConfirmed",
    agent_reported: "workspaceNav.calendarPage.event.actualAgentReported",
    linked_run: "workspaceNav.calendarPage.event.actualLinkedRun",
    system_observed: "workspaceNav.calendarPage.event.actualSystemObserved",
};
