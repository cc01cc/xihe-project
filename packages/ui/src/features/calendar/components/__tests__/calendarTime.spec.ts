import { describe, expect, it } from "vitest";
import {
    buildCalendarDayLayouts,
    calendarWeekDays,
    clockLabel,
    eventClockLabel,
    floorScrollMinute,
    monthFirstVisibleRow,
    resolveWeekInitialScrollTarget,
} from "../calendarTime";
import type { CalendarEventRow } from "../calendarTypes";

function localEvent(
    startsAt: Date,
    endsAt: Date,
    overrides: Partial<CalendarEventRow> = {},
): CalendarEventRow {
    return {
        id: "evt-time",
        workspaceId: "ws-1",
        ownerUserId: "user-1",
        creatorType: "human",
        createdByUserId: "user-1",
        createdByAgentPrincipalId: null,
        view: "schedule",
        status: "accepted",
        title: "Time consistency",
        description: null,
        startsAt: startsAt.toISOString(),
        endsAt: endsAt.toISOString(),
        timezone: "Asia/Singapore",
        availability: "busy",
        disturbance: "async",
        agentQuestionPolicy: "allowed",
        visibility: "private",
        occurrenceKey: "once",
        participants: [],
        refs: [],
        scheduledTaskId: null,
        linkedRunId: null,
        conclusion: null,
        actualSource: null,
        confirmedByUserId: null,
        confirmedAt: null,
        preparationEnabled: false,
        revision: 1,
        createdAt: startsAt.toISOString(),
        updatedAt: startsAt.toISOString(),
        ...overrides,
    };
}

describe("calendarTime minute consistency", () => {
    it("uses the same floor-to-minute rule in month and week labels", () => {
        const start = new Date(2026, 11, 2, 14, 23, 40);
        const end = new Date(2026, 11, 2, 15, 23, 40);
        const event = localEvent(start, end);
        const layout = buildCalendarDayLayouts([event], [new Date(2026, 11, 2)])[0]!;
        const segment = layout.segments[0]!;

        expect(eventClockLabel(event)).toBe("14:23–15:23");
        expect(`${clockLabel(segment.startMinute)}–${clockLabel(segment.endMinute)}`).toBe(
            "14:23–15:23",
        );
    });

    it("does not round seconds up to the next minute", () => {
        const start = new Date(2026, 11, 2, 14, 23, 59);
        const end = new Date(2026, 11, 2, 14, 24, 59);
        const event = localEvent(start, end);
        const segment = buildCalendarDayLayouts([event], [new Date(2026, 11, 2)])[0]!.segments[0]!;

        expect(eventClockLabel(event)).toBe("14:23–14:24");
        expect(clockLabel(segment.startMinute)).toBe("14:23");
        expect(clockLabel(segment.endMinute)).toBe("14:24");
    });

    it("keeps an event ending at the next midnight on 24:00 in both views", () => {
        const event = localEvent(new Date(2026, 11, 2, 23, 30), new Date(2026, 11, 3, 0, 0));
        const segment = buildCalendarDayLayouts([event], [new Date(2026, 11, 2)])[0]!.segments[0]!;

        expect(eventClockLabel(event)).toBe("23:30–24:00");
        expect(clockLabel(segment.endMinute)).toBe("24:00");
    });
});

describe("resolveWeekInitialScrollTarget", () => {
    const anchor = new Date(2026, 11, 2, 10, 0);
    const week = calendarWeekDays(anchor);

    it("anchors on today's upcoming event instead of 01:00", () => {
        const event = localEvent(new Date(2026, 11, 2, 14, 0), new Date(2026, 11, 2, 15, 0));
        const target = resolveWeekInitialScrollTarget([event], week, anchor);

        expect(target.reason).toBe("now");
        expect(target.minute).toBe(9 * 60);
        expect(target.minute % 60).toBe(0);
        expect(target.eventId).toBe("evt-time");
    });

    it("uses current time when today is in the week and there are no events", () => {
        const target = resolveWeekInitialScrollTarget([], week, anchor);

        expect(target).toEqual({ minute: 9 * 60, reason: "now" });
    });

    it("falls back to the first event when today is outside the week", () => {
        const event = localEvent(
            new Date(2026, 11, 4, 14, 23, 40),
            new Date(2026, 11, 4, 15, 23, 40),
        );
        const target = resolveWeekInitialScrollTarget([event], week, new Date(2027, 0, 15, 10, 0));

        expect(target.reason).toBe("event");
        expect(target.minute).toBe(13 * 60);
        expect(target.minute % 60).toBe(0);
        expect(target.eventId).toBe("evt-time");
    });

    it("stops at the workday start when the week has no events and today is away", () => {
        const target = resolveWeekInitialScrollTarget([], week, new Date(2027, 0, 15, 10, 0));

        expect(target).toEqual({ minute: 8 * 60, reason: "workday" });
    });

    it("avoids 01:00 for an empty day outside working hours", () => {
        const target = resolveWeekInitialScrollTarget([], week, new Date(2026, 11, 2, 2, 0));

        expect(target).toEqual({ minute: 8 * 60, reason: "workday" });
    });

    it("rounds every scroll reason down to a whole hour", () => {
        expect(floorScrollMinute(0)).toBe(0);
        expect(floorScrollMinute(59 + 59)).toBe(60);
        expect(floorScrollMinute(10 * 60 + 30)).toBe(10 * 60);
        expect(floorScrollMinute(24 * 60)).toBe(23 * 60);
        expect(floorScrollMinute(-30)).toBe(0);
    });

    it("never opens the week on the half-hour 01:00 offset", () => {
        const halfPastOne = new Date(2026, 11, 2, 1, 30);
        const target = resolveWeekInitialScrollTarget([], week, halfPastOne);

        expect(target).toEqual({ minute: 8 * 60, reason: "workday" });
        expect(target.minute % 60).toBe(0);
    });
});

describe("monthFirstVisibleRow", () => {
    it("opens the month on today's full week", () => {
        const today = new Date(2026, 11, 16);
        expect(monthFirstVisibleRow(new Date(2026, 11, 1), today)).toBe(2);
    });

    it("falls back to the first row when today is outside the anchored month", () => {
        expect(monthFirstVisibleRow(new Date(2026, 10, 1), new Date(2026, 11, 16))).toBe(0);
    });
});
