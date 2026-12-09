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
    it("keeps a subject-bearing name unchanged", () => {
        const rows = subscriptionsFromCalendars([calendar({ id: "c1", name: "Lead 的日历" })]);

        expect(rows[0]?.name).toBe("Lead 的日历");
        expect(rows[0]?.identity.label).toBe("Lead 的日历");
    });

    it("never renders the legacy generic seed names", () => {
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

        expect(rows.map((row) => row.name)).toEqual(["Human 11111111", "Agent 22222222"]);
        expect(rows.map((row) => row.name)).not.toContain("human calendar");
        expect(rows.map((row) => row.name)).not.toContain("agent calendar");
    });
});
