import { describe, expect, it } from "vitest";

import { subscriptionsFromCalendars } from "../calendarSubscriptions";
import type { CalendarListEntry } from "../calendarTypes";

function calendar(
    overrides: Partial<CalendarListEntry> & Pick<CalendarListEntry, "id">,
): CalendarListEntry {
    return {
        name: "Admin 的日历",
        ownerPrincipalKind: "human",
        ownerPrincipalId: "11111111-1111-1111-1111-111111111111",
        workspaceId: null,
        accessGroup: "mine",
        effectiveVisibility: { timeVisibility: "full_details" },
        writeEvents: true,
        defaultCalendar: true,
        status: "active",
        ...overrides,
    };
}

describe("calendar subscriptions", () => {
    it("keeps real member and Agent names distinct", () => {
        const rows = subscriptionsFromCalendars([
            calendar({ id: "c1", name: "Admin 的日历" }),
            calendar({
                id: "c2",
                name: "Lead 的日历",
                ownerPrincipalKind: "agent",
                ownerPrincipalId: "22222222-2222-2222-2222-222222222222",
                accessGroup: "agent",
            }),
            calendar({
                id: "c3",
                name: "WorkerA 的日历",
                ownerPrincipalKind: "agent",
                ownerPrincipalId: "33333333-3333-3333-3333-333333333333",
                accessGroup: "agent",
            }),
        ]);

        expect(rows.map((row) => row.name)).toEqual([
            "Admin 的日历",
            "Lead 的日历",
            "WorkerA 的日历",
        ]);
        expect(new Set(rows.map((row) => row.calendarId)).size).toBe(3);
        expect(rows.map((row) => row.identity.label)).toEqual(rows.map((row) => row.name));
    });

    it("uses only the short owner ID when a legacy generic name remains", () => {
        const rows = subscriptionsFromCalendars([
            calendar({ id: "c1", name: "human calendar" }),
            calendar({
                id: "c2",
                name: "agent calendar",
                ownerPrincipalKind: "agent",
                ownerPrincipalId: "22222222-2222-2222-2222-222222222222",
                accessGroup: "agent",
            }),
        ]);

        expect(rows.map((row) => row.name)).toEqual(["11111111", "22222222"]);
        expect(rows.map((row) => row.name)).not.toContain("human calendar");
        expect(rows.map((row) => row.name)).not.toContain("agent calendar");
    });

    it("keeps long calendar names intact for the subscription list to wrap", () => {
        const longName = "DecisionGuard 的长名称日历用于确认窗口内的全部审批请求";
        const rows = subscriptionsFromCalendars([calendar({ id: "c1", name: longName })]);

        expect(rows[0]?.name).toBe(longName);
    });
});
