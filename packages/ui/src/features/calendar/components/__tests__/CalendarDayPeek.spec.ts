import { mount } from "@vue/test-utils";
import { describe, expect, it } from "vitest";
import { i18n } from "../../../../i18n";
import CalendarDayPeek from "../CalendarDayPeek.vue";
import type { CalendarEventRow } from "../calendarTypes";

function event(overrides: Partial<CalendarEventRow> = {}): CalendarEventRow {
    return {
        id: "event-1",
        workspaceId: "ws-1",
        ownerUserId: "user-1",
        creatorType: "human",
        createdByUserId: "user-1",
        createdByAgentPrincipalId: null,
        view: "schedule",
        status: "accepted",
        title: "Release review",
        description: null,
        startsAt: "2026-12-03T01:00:00.000Z",
        endsAt: "2026-12-03T02:00:00.000Z",
        timezone: "Asia/Singapore",
        availability: "busy",
        disturbance: "async",
        agentQuestionPolicy: "async_only",
        visibility: "workspace",
        occurrenceKey: "occurrence-1",
        participants: [{ type: "agent", id: "agent-1", label: "Lead" }],
        refs: [],
        scheduledTaskId: null,
        linkedRunId: null,
        conclusion: null,
        actualSource: null,
        confirmedByUserId: null,
        confirmedAt: null,
        preparationEnabled: false,
        revision: 1,
        createdAt: "2026-12-01T00:00:00.000Z",
        updatedAt: "2026-12-01T00:00:00.000Z",
        ...overrides,
    } as CalendarEventRow;
}

function mountPeek(events: CalendarEventRow[], focusedEventId?: string) {
    return mount(CalendarDayPeek, {
        props: {
            events,
            date: new Date("2026-12-03T00:00:00.000Z"),
            focusedEventId,
        },
        global: { plugins: [i18n] },
    });
}

describe("CalendarDayPeek", () => {
    it("lists only events for the requested day and hides source on scheduled events", () => {
        const wrapper = mountPeek([
            event(),
            event({ id: "other-day", startsAt: "2026-12-04T01:00:00.000Z" }),
        ]);
        expect(wrapper.text()).toContain("Release review");
        expect(wrapper.find('[data-testid="calendar-day-peek-event-other-day"]').exists()).toBe(
            false,
        );
        expect(wrapper.text()).not.toContain("本人确认");
    });

    it("labels actual sources and marks the focused event", () => {
        const wrapper = mountPeek(
            [
                event({
                    id: "actual-agent",
                    view: "actual",
                    actualSource: "agent_reported",
                    title: "Agent report",
                }),
                event({
                    id: "actual-system",
                    view: "actual",
                    actualSource: "system_observed",
                    title: "System observation",
                }),
            ],
            "actual-agent",
        );
        expect(wrapper.text()).toContain("智能体上报");
        expect(wrapper.text()).toContain("系统观测");
        expect(
            wrapper.get('[data-testid="calendar-day-peek-event-actual-agent"]').classes(),
        ).toContain("border-selected-indicator");
    });

    it("emits open for the selected event and exposes an empty day state", async () => {
        const wrapper = mountPeek([event()]);
        await wrapper.get('[data-testid="calendar-day-peek-event-event-1"]').trigger("click");
        expect(wrapper.emitted("open")).toEqual([["event-1"]]);
        const empty = mountPeek([]);
        expect(empty.find('[data-testid="calendar-day-peek-empty"]').exists()).toBe(true);
    });

    it("renders each event row as a button without a nested link", () => {
        // The shared hover preview was retired from this peek; the still-binding rule is that the
        // row is the single interactive target and never nests an anchor inside it.
        const wrapper = mountPeek([event()]);
        const row = wrapper.find('[data-testid="calendar-day-peek-event-event-1"]');
        expect(row.exists()).toBe(true);
        expect(row.element.tagName).toBe("BUTTON");
        expect(wrapper.find('[data-testid="calendar-day-peek-event-event-1"] a').exists()).toBe(
            false,
        );
    });
});
