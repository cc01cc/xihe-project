export type CalendarViewKind = "schedule" | "actual";
export type CalendarStatus = "proposed" | "accepted" | "declined" | "cancelled" | "confirmed";
export type CalendarAvailability = "free" | "busy" | "tentative";
export type CalendarDisturbance = "silent" | "async" | "urgent" | "live";
export type CalendarAgentQuestionPolicy = "allowed" | "async_only" | "blocked";
export type CalendarVisibility = "private" | "workspace";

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
    occurrenceKey: string;
    participants: CalendarParticipant[];
    refs: CalendarRef[];
    scheduledTaskId: string | null;
    linkedRunId: string | null;
    conclusion: string | null;
    actualSource: "human_confirmed" | "agent_reported" | "linked_run" | null;
    confirmedByUserId: string | null;
    confirmedAt: string | null;
    preparationEnabled: boolean;
    revision: number;
    createdAt: string;
    updatedAt: string;
}

export interface CalendarEventInput {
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

export const AVAILABILITY_LABELS: Record<CalendarAvailability, string> = {
    free: "空闲",
    busy: "忙",
    tentative: "暂定",
};

export const DISTURBANCE_LABELS: Record<CalendarDisturbance, string> = {
    silent: "静默",
    async: "异步",
    urgent: "紧急",
    live: "实时",
};

export const QUESTION_POLICY_LABELS: Record<CalendarAgentQuestionPolicy, string> = {
    allowed: "允许提问",
    async_only: "仅异步提问",
    blocked: "禁止提问",
};

export const STATUS_LABELS: Record<CalendarStatus, string> = {
    proposed: "待接受",
    accepted: "已接受",
    declined: "已拒绝",
    cancelled: "已取消",
    confirmed: "已确认",
};
