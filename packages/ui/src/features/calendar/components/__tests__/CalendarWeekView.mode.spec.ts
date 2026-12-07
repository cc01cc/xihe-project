import { beforeEach, describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { i18n } from "../../../../i18n";
import CalendarWeekView from "../CalendarWeekView.vue";
import EntityPeekPopover from "../../../../components/EntityPeekPopover.vue";
import type { CalendarEventRow } from "../calendarTypes";

function event(overrides: Partial<CalendarEventRow> = {}): CalendarEventRow {
    const startsAt = new Date(2026, 11, 2, 14, 23, 40);
    const endsAt = new Date(2026, 11, 2, 15, 23, 40);
    return {
        id: "evt-week",
        workspaceId: "ws-1",
        ownerUserId: "user-1",
        creatorType: "agent",
        createdByUserId: "user-1",
        createdByAgentPrincipalId: "agent-1",
        view: "schedule",
        status: "accepted",
        title: "周会",
        description: null,
        startsAt: startsAt.toISOString(),
        endsAt: endsAt.toISOString(),
        timezone: "Asia/Singapore",
        availability: "busy",
        disturbance: "async",
        agentQuestionPolicy: "allowed",
        visibility: "private",
        occurrenceKey: "once",
        participants: [
            { type: "human", id: "user-1", label: "owner" },
            { type: "agent", id: "agent-1", label: "Scout" },
        ],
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

function identityVariables(element: { attributes(name: string): string | undefined }) {
    const style = element.attributes("style") ?? "";
    return Object.fromEntries(
        [...style.matchAll(/(--calendar-identity-[\w-]+):\s*([^;]+)/g)].map(([, name, value]) => [
            name!,
            value!.trim(),
        ]),
    );
}

function mountWeek(
    mode?: "schedule" | "actual",
    options: { events?: CalendarEventRow[]; anchor?: Date } = {},
) {
    return mount(CalendarWeekView, {
        props: {
            events: options.events ?? [],
            busyBlocks: [],
            anchor: options.anchor ?? new Date("2026-12-02T12:00:00Z"),
            ...(mode ? { mode } : {}),
        },
        global: { plugins: [i18n] },
    });
}

describe("CalendarWeekView empty-state mode", () => {
    beforeEach(() => {
        i18n.global.locale.value = "zh-Hans";
    });

    it("keeps schedule wording in the default schedule mode", () => {
        const view = mountWeek();
        const text = view.get('[data-testid="calendar-week-view"]').text();

        expect(text).toContain("这一周还没有安排");
        expect(text).toContain("新建日程");
        expect(text).not.toContain("实际记录");
        expect(view.get('[data-testid="calendar-week-grid"]').attributes("aria-label")).toBe(
            "周时间网格",
        );
    });

    it("uses actual-record wording without promising a new schedule", () => {
        const view = mountWeek("actual");
        const text = view.get('[data-testid="calendar-week-view"]').text();

        expect(text).toContain("这一周还没有实际记录");
        expect(text).toContain("记录一条实际活动");
        expect(text).not.toContain("新建日程");
        expect(view.get('[data-testid="calendar-week-grid"]').attributes("aria-label")).toBe(
            "实际周时间网格",
        );
    });

    it("keeps identity color, status badges, actual source, and EntityPeek on week chips", () => {
        const view = mountWeek("actual", {
            events: [
                event({
                    view: "actual",
                    status: "proposed",
                    actualSource: "agent_reported",
                    title: "Agent 巡检",
                }),
            ],
        });
        const segment = view.get('[data-testid="calendar-week-event-evt-week-2026-12-02"]');

        expect(segment.attributes("data-calendar-identity")).toBe("agent:agent-1");
        expect(segment.attributes("data-status")).toBe("proposed");
        expect(segment.classes()).toContain("border-dashed");
        expect(segment.text()).toContain("待接受");
        expect(segment.text()).toContain("智能体上报");
        expect(segment.text()).toContain("↗");
        expect(segment.text()).toContain("14:23–15:23");
        expect(segment.attributes("data-entity-peek-trigger")).toBeDefined();
        expect(view.findAllComponents(EntityPeekPopover)).toHaveLength(1);
        expect(view.find('[data-testid="entity-peek-popover"]').exists()).toBe(false);
    });

    it("keeps week chip colors identity-only across statuses and principals", () => {
        const view = mountWeek("actual", {
            events: [
                event({
                    id: "proposed",
                    view: "actual",
                    status: "proposed",
                    actualSource: "agent_reported",
                }),
                event({
                    id: "accepted",
                    view: "actual",
                    status: "accepted",
                    actualSource: "linked_run",
                }),
                event({
                    id: "other-identity",
                    view: "actual",
                    status: "accepted",
                    createdByAgentPrincipalId: "agent-2",
                    actualSource: "system_observed",
                }),
            ],
        });
        const proposed = view.get('[data-testid="calendar-week-event-proposed-2026-12-02"]');
        const accepted = view.get('[data-testid="calendar-week-event-accepted-2026-12-02"]');
        const otherIdentity = view.get(
            '[data-testid="calendar-week-event-other-identity-2026-12-02"]',
        );
        const identityColorClasses =
            /(?:^|\s)(?:bg|border|text)-(?:sky|emerald|amber|violet|rose|cyan|lime|orange|teal)(?:-|\/|$)/;

        expect(proposed.classes().join(" ")).not.toMatch(identityColorClasses);
        expect(accepted.classes().join(" ")).not.toMatch(identityColorClasses);
        expect(otherIdentity.classes().join(" ")).not.toMatch(identityColorClasses);
        expect(identityVariables(proposed)).toEqual(identityVariables(accepted));
        expect(identityVariables(otherIdentity)["--calendar-identity-background"]).not.toBe(
            identityVariables(proposed)["--calendar-identity-background"],
        );
        expect(proposed.classes()).toContain("border-dashed");
        expect(accepted.classes()).toContain("border-solid");
        expect(
            view.get('[data-testid="calendar-week-event-status-proposed-2026-12-02"]').text(),
        ).toBe("待接受");
        const source = view.get('[data-testid="calendar-week-event-source-proposed-2026-12-02"]');
        expect(source.text()).toContain("智能体上报");
        expect(source.text()).toContain("↗");
    });

    it("exposes a readable initial scroll target for today with events", () => {
        const now = new Date();
        const start = new Date(now.getFullYear(), now.getMonth(), now.getDate(), 14, 0);
        const end = new Date(now.getFullYear(), now.getMonth(), now.getDate(), 15, 0);
        const view = mountWeek("schedule", {
            anchor: now,
            events: [event({ startsAt: start.toISOString(), endsAt: end.toISOString() })],
        });

        const minute = Number(
            view.get('[data-testid="calendar-week-view"]').attributes("data-initial-minute"),
        );
        const reason = view
            .get('[data-testid="calendar-week-view"]')
            .attributes("data-initial-reason");
        expect(minute).toBeGreaterThanOrEqual(0);
        expect(minute).toBeLessThanOrEqual(14 * 60);
        expect(["now", "event"]).toContain(reason);
        expect(view.find('[data-testid="calendar-week-empty-hint"]').exists()).toBe(false);
    });

    it("falls back to the workday and keeps the empty hint readable", () => {
        const view = mountWeek("schedule", {
            anchor: new Date(2030, 5, 5),
            events: [],
        });
        const root = view.get('[data-testid="calendar-week-view"]');

        expect(root.attributes("data-initial-minute")).toBe("480");
        expect(root.attributes("data-initial-reason")).toBe("workday");
        expect(view.get('[data-testid="calendar-week-empty-hint"]').text()).toContain(
            "这一周还没有安排",
        );
    });
});
