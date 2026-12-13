import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { nextTick, reactive } from "vue";
import CalendarView from "../../pages/CalendarView.vue";
import { i18n } from "../../../../i18n";
import { request } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import type { CalendarEventRow, CalendarListEntry } from "../calendarTypes";

const routeState = vi.hoisted(() => ({
    query: {} as Record<string, string>,
    proxy: null as null | { query: Record<string, string> },
}));

const replaceSpy = vi.hoisted(() =>
    vi.fn<(to: { query?: Record<string, unknown> }) => Promise<void>>(async () => {}),
);

vi.mock("vue-router", () => {
    const reactiveRoute = reactive(routeState);
    routeState.proxy = reactiveRoute;
    return {
        useRoute: () => reactiveRoute,
        useRouter: () => ({ replace: replaceSpy }),
    };
});

function setRouteQuery(query: Record<string, string>): void {
    if (!routeState.proxy) throw new Error("calendar route mock is not reactive yet");
    routeState.proxy.query = query;
}

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: vi.fn<typeof actual.request>(),
    };
});

const mockedRequest = vi.mocked(request);
let wrapper: VueWrapper | null = null;

function event(overrides: Partial<CalendarEventRow> = {}): CalendarEventRow {
    return {
        id: "evt-1",
        workspaceId: "ws-1",
        calendarId: "cal-1",
        ownerUserId: "user-1",
        creatorType: "human",
        createdByUserId: "user-1",
        createdByAgentPrincipalId: null,
        view: "schedule",
        status: "accepted",
        title: "产品周会",
        description: null,
        startsAt: "2026-12-02T01:00:00Z",
        endsAt: "2026-12-02T02:00:00Z",
        timezone: "Asia/Singapore",
        availability: "busy",
        disturbance: "async",
        agentQuestionPolicy: "allowed",
        visibility: "private",
        effectiveVisibility: { timeVisibility: "full_details" },
        occurrenceKey: "weekly:2026-12-02",
        participants: [{ type: "human", id: "user-1", label: "owner" }],
        refs: [],
        scheduledTaskId: null,
        linkedRunId: null,
        conclusion: null,
        actualSource: null,
        confirmedByUserId: null,
        confirmedAt: null,
        preparationEnabled: false,
        revision: 1,
        createdAt: "2026-12-01T00:00:00Z",
        updatedAt: "2026-12-01T00:00:00Z",
        ...overrides,
    };
}

function calendar(
    overrides: Partial<CalendarListEntry> & Pick<CalendarListEntry, "id">,
): CalendarListEntry {
    return {
        name: "产品日历",
        ownerPrincipalKind: "human",
        ownerPrincipalId: "user-1",
        workspaceId: "ws-1",
        accessGroup: "mine",
        effectiveVisibility: { timeVisibility: "full_details" },
        writeEvents: true,
        defaultCalendar: true,
        status: "active",
        ...overrides,
    };
}

function calendarsResponse(...rows: CalendarListEntry[]): { calendars: CalendarListEntry[] } {
    return {
        calendars: rows.map((row) =>
            i18n.global.locale.value === "en"
                ? Object.assign(row, { name: "Product calendar" })
                : row,
        ),
    };
}

function calendarFor(eventRow: CalendarEventRow): CalendarListEntry {
    const isAgent = eventRow.creatorType === "agent";
    return calendar({
        id: eventRow.calendarId ?? "cal-1",
        name: isAgent ? "Agent 日历" : "产品日历",
        ownerPrincipalKind: isAgent ? "agent" : "human",
        ownerPrincipalId: isAgent
            ? (eventRow.createdByAgentPrincipalId ?? "agent-1")
            : eventRow.ownerUserId,
        accessGroup: isAgent ? "agent" : "mine",
        effectiveVisibility: eventRow.effectiveVisibility,
    });
}

async function mountView(options: { attach?: boolean } = {}): Promise<VueWrapper> {
    wrapper = mount(CalendarView, {
        global: { plugins: [i18n] },
        ...(options.attach ? { attachTo: document.body } : {}),
    });
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    vi.clearAllMocks();
    for (let index = localStorage.length - 1; index >= 0; index -= 1) {
        const key = localStorage.key(index);
        if (key?.startsWith("xihe-calendar-subscriptions:")) localStorage.removeItem(key);
    }
    replaceSpy.mockClear();
    i18n.global.locale.value = "zh-Hans";
    setRouteQuery({ workspaceId: "ws-1" });
    mockedRequest.mockImplementation((async (path: string) => {
        if (path.startsWith("/calendar/events?")) {
            return { events: [event()] };
        }
        if (path.includes("/calendar/availability?")) {
            return {
                workspaceId: "ws-1",
                from: "2026-12-01T00:00:00Z",
                to: "2026-12-31T00:00:00Z",
                blocks: [
                    {
                        ownerUserId: "user-2",
                        startsAt: "2026-12-02T03:00:00Z",
                        endsAt: "2026-12-02T04:00:00Z",
                        availability: "busy",
                        masked: true,
                        title: "私密评审",
                    },
                ],
            };
        }
        if (path === "/calendar/calendars") {
            return calendarsResponse(calendar({ id: "cal-1" }));
        }
        return event();
    }) as never);
});

afterEach(() => {
    vi.useRealTimers();
    for (let index = localStorage.length - 1; index >= 0; index -= 1) {
        const key = localStorage.key(index);
        if (key?.startsWith("xihe-calendar-subscriptions:")) localStorage.removeItem(key);
    }
    i18n.global.locale.value = "zh-Hans";
    wrapper?.unmount();
    wrapper = null;
});

describe("CalendarView (part 2/3)", () => {
    it("selects a week-grid event and exposes its actions without leaving the grid", async () => {
        setRouteQuery({ workspaceId: "ws-1", anchor: "2026-12-02" });
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?")) {
                return {
                    events: [
                        event({
                            status: "proposed",
                            creatorType: "agent",
                            title: "Agent 提议的日程",
                        }),
                    ],
                };
            }
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars")
                return calendarsResponse(
                    calendarFor(
                        event({
                            status: "proposed",
                            creatorType: "agent",
                            title: "Agent 提议的日程",
                        }),
                    ),
                );
            return event({ status: "accepted" });
        }) as never);

        const view = await mountView();
        await view.get('[data-testid="calendar-layout-week"]').trigger("click");
        await flushPromises();

        const segment = view.find('[data-testid="calendar-week-event-evt-1-2026-12-02"]');
        expect(segment.exists()).toBe(true);
        await segment.trigger("click");

        expect(view.get('[data-testid="calendar-grid-selected"]').text()).toContain(
            "Agent 提议的日程",
        );
        const accept = view.findAll("button").find((button) => button.text() === "接受");
        expect(accept).toBeTruthy();
        await accept!.trigger("click");
        await flushPromises();

        const patch = mockedRequest.mock.calls.find(([path]) => path === "/calendar/events/evt-1");
        expect(patch?.[1]).toEqual(
            expect.objectContaining({
                method: "PATCH",
                body: JSON.stringify({
                    action: "accept",
                    expectedRevision: 1,
                }),
            }),
        );
    });

    it("resolves ?focus=calendar:<id> to the event's day and week view", async () => {
        setRouteQuery({ workspaceId: "ws-1", focus: "calendar:evt-1" });
        const view = await mountView();

        expect(view.get('[data-testid="calendar-layout-week"]').attributes("aria-pressed")).toBe(
            "true",
        );
        expect(view.get('[data-testid="calendar-period-label"]').text()).toContain("2026");
        expect(view.find('[data-testid="calendar-event-evt-1"]').exists()).toBe(true);
    });

    it("writes the status filter to the URL query", async () => {
        const view = await mountView();
        await view.get('[data-testid="calendar-status-proposed"]').trigger("click");
        expect(replaceSpy).toHaveBeenCalledWith({
            query: expect.objectContaining({ status: "proposed" }),
        });
        await view.get('[data-testid="calendar-status-proposed"]').trigger("click");
        expect(replaceSpy).toHaveBeenCalledWith({
            query: expect.not.objectContaining({ status: "proposed" }),
        });
    });

    it("filters the visible list by status and reapplies the query on load", async () => {
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?")) {
                return {
                    events: [
                        event({ id: "accepted-1", status: "accepted", title: "Accepted event" }),
                        event({ id: "proposed-1", status: "proposed", title: "Proposed event" }),
                    ],
                };
            }
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars") return calendarsResponse(calendarFor(event()));
            return event();
        }) as never);

        const view = await mountView();
        await view.get('[data-testid="calendar-layout-list"]').trigger("click");
        await flushPromises();
        expect(view.find('[data-testid="calendar-event-accepted-1"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-event-proposed-1"]').exists()).toBe(true);

        await view.get('[data-testid="calendar-status-proposed"]').trigger("click");
        await flushPromises();
        expect(view.find('[data-testid="calendar-event-accepted-1"]').exists()).toBe(false);
        expect(view.find('[data-testid="calendar-event-proposed-1"]').exists()).toBe(true);
        expect(
            view.get('[data-testid="calendar-status-proposed"]').attributes("aria-pressed"),
        ).toBe("true");
    });

    it("reapplies a status filter from the URL query on first load", async () => {
        setRouteQuery({ workspaceId: "ws-1", anchor: "2026-12-02", status: "proposed" });
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?")) {
                return {
                    events: [
                        event({ id: "accepted-1", status: "accepted", title: "Accepted event" }),
                        event({ id: "proposed-1", status: "proposed", title: "Proposed event" }),
                    ],
                };
            }
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars") return calendarsResponse(calendarFor(event()));
            return event();
        }) as never);

        const view = await mountView();
        await view.get('[data-testid="calendar-layout-list"]').trigger("click");
        await flushPromises();

        expect(view.find('[data-testid="calendar-event-accepted-1"]').exists()).toBe(false);
        expect(view.find('[data-testid="calendar-event-proposed-1"]').exists()).toBe(true);
        expect(
            view.get('[data-testid="calendar-status-proposed"]').attributes("aria-pressed"),
        ).toBe("true");
    });

    it("renders event refs as entity links in the event card", async () => {
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?")) {
                return {
                    events: [
                        event({
                            refs: [{ type: "task", id: "task-42" }],
                        }),
                    ],
                };
            }
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars") return calendarsResponse(calendarFor(event()));
            return event();
        }) as never);

        const view = await mountView();
        await view.get('[data-testid="calendar-layout-list"]').trigger("click");
        await flushPromises();

        const links = view.findAll('[data-testid="calendar-event-evt-1"] a[data-entity-link]');
        expect(links).toHaveLength(1);
        expect(links[0]!.attributes("href")).toContain("focus=task");
        expect(links[0]!.attributes("href")).toContain("task-42");
        expect(links[0]!.attributes("data-entity-peek-trigger")).toBeDefined();
    });

    it("opens the month chip preview on focus", async () => {
        setRouteQuery({ workspaceId: "ws-1", anchor: "2026-12-02" });
        const view = await mountView({ attach: true });
        const chip = view.get('[data-testid="calendar-month-event-2026-12-02-evt-1"]');

        expect(chip.attributes("data-entity-peek-trigger")).toBeDefined();
        vi.useFakeTimers();
        try {
            await chip.trigger("focus");
            await vi.advanceTimersByTimeAsync(400);
            await nextTick();
            const popover = document.querySelector('[data-testid="entity-peek-popover"]');
            expect(popover).not.toBeNull();
            expect(popover!.textContent).toContain("产品周会");
        } finally {
            vi.useRealTimers();
        }
    });

    it("opens and closes the mobile calendar subscription sheet", async () => {
        const view = await mountView({ attach: true });
        const trigger = view.get('[data-testid="calendar-sidebar-sources-mobile"]');
        expect(trigger.attributes("aria-expanded")).toBe("false");

        await trigger.trigger("click");
        await flushPromises();
        await nextTick();
        expect(trigger.attributes("aria-expanded")).toBe("true");
        const sheet = document.querySelector('[data-testid="calendar-sources-sheet"]');
        expect(sheet).not.toBeNull();
        expect(sheet!.textContent).toContain("我的日历");
        expect(sheet!.textContent).toContain("我负责的 Agent");
        expect(sheet!.textContent).toContain("成员");

        const close = sheet!.querySelector<HTMLElement>('[data-testid="sheet-close"]');
        expect(close).not.toBeNull();
        close!.click();
        await flushPromises();
        await nextTick();
        expect(trigger.attributes("aria-expanded")).toBe("false");
    });

    it("reapplies focus when the same page moves from one calendar entity to another", async () => {
        const first = event();
        const second = event({
            id: "evt-2",
            title: "架构评审",
            startsAt: "2026-12-09T01:00:00Z",
            endsAt: "2026-12-09T02:00:00Z",
            occurrenceKey: "weekly:2026-12-09",
        });
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?")) return { events: [first, second] };
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars") return calendarsResponse(calendarFor(first));
            return first;
        }) as never);
        setRouteQuery({ workspaceId: "ws-1", focus: "calendar:evt-1" });
        const view = await mountView();
        expect(view.get('[data-testid="calendar-grid-selected"]').text()).toContain("产品周会");

        setRouteQuery({ workspaceId: "ws-1", focus: "calendar:evt-2" });
        await nextTick();
        await flushPromises();
        expect(view.get('[data-testid="calendar-grid-selected"]').text()).toContain("架构评审");
        expect(view.find('[data-testid="calendar-week-event-evt-2-2026-12-09"]').exists()).toBe(
            true,
        );

        // Browser back: focus returns to the first entity without remounting the page.
        setRouteQuery({ workspaceId: "ws-1", focus: "calendar:evt-1" });
        await nextTick();
        await flushPromises();
        expect(view.get('[data-testid="calendar-grid-selected"]').text()).toContain("产品周会");
        expect(view.find('[data-testid="calendar-week-event-evt-1-2026-12-02"]').exists()).toBe(
            true,
        );

        // A missing target must not poison the keyed application state for the next return.
        setRouteQuery({ workspaceId: "ws-1", focus: "calendar:missing" });
        await nextTick();
        await flushPromises();
        expect(view.find('[data-testid="calendar-grid-selected"]').exists()).toBe(false);

        setRouteQuery({ workspaceId: "ws-1", focus: "calendar:evt-1" });
        await nextTick();
        await flushPromises();
        expect(view.get('[data-testid="calendar-grid-selected"]').text()).toContain("产品周会");
    });

    it("keeps one calendar sidebar with personal, Agent, and member subscription groups", async () => {
        const view = await mountView();

        expect(view.findAll('[data-testid="calendar-sidebar"]')).toHaveLength(1);
        expect(view.findAll('[data-testid="calendar-mini-month"]')).toHaveLength(1);
        expect(view.find('[data-testid="calendar-team-busy"]').exists()).toBe(false);

        const personalGroup = view.get('[data-testid="calendar-subscription-group-personal"]');
        expect(personalGroup.text()).toContain("我的日历");
        expect(view.get('[data-testid="calendar-subscription-group-agent"]').text()).toContain(
            "我负责的 Agent",
        );
        expect(view.get('[data-testid="calendar-subscription-group-member"]').text()).toContain(
            "成员",
        );
        const personal = personalGroup.get('[data-testid="calendar-source-cal-1"]');
        expect(personal.attributes("aria-pressed")).toBe("true");
        await personal.trigger("click");
        expect(personal.attributes("aria-pressed")).toBe("false");
        expect(view.find('[data-testid="calendar-event-evt-1"]').exists()).toBe(false);
    });

    it("derives the three subscription groups only from calendars accessGroup", async () => {
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?")) return { events: [event()] };
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars")
                return calendarsResponse(
                    calendar({
                        id: "cal-mine",
                        name: "我的",
                        ownerPrincipalId: "user-1",
                        accessGroup: "mine",
                    }),
                    calendar({
                        id: "cal-agent",
                        name: "Agent 日历",
                        ownerPrincipalKind: "agent",
                        ownerPrincipalId: "agent-1",
                        accessGroup: "agent",
                        writeEvents: false,
                        defaultCalendar: false,
                    }),
                    calendar({
                        id: "cal-member",
                        name: "同事日历",
                        ownerPrincipalId: "user-2",
                        accessGroup: "member",
                        writeEvents: false,
                        defaultCalendar: false,
                    }),
                );
            return event();
        }) as never);

        const view = await mountView();
        const groups = [
            view.get('[data-testid="calendar-subscription-group-personal"]'),
            view.get('[data-testid="calendar-subscription-group-agent"]'),
            view.get('[data-testid="calendar-subscription-group-member"]'),
        ];
        expect(groups[0]!.findAll("[data-calendar-id]")).toHaveLength(1);
        expect(groups[1]!.findAll("[data-calendar-id]")).toHaveLength(1);
        expect(groups[2]!.findAll("[data-calendar-id]")).toHaveLength(1);
        expect(view.find('[data-testid="calendar-subscription-group-workspace"]').exists()).toBe(
            false,
        );
        expect(
            groups[0]!
                .get('[data-testid="calendar-source-cal-mine"]')
                .attributes("data-time-visibility"),
        ).toBe("full_details");
    });

    it("renders each Agent calendar by its full subject name", async () => {
        const longAgentName = "DecisionGuard 的日历用于查看完整审批与运行窗口";
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?")) return { events: [] };
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars")
                return calendarsResponse(
                    calendar({
                        id: "cal-agent-lead",
                        name: "Lead 的日历",
                        ownerPrincipalKind: "agent",
                        ownerPrincipalId: "agent-lead",
                        accessGroup: "agent",
                        writeEvents: false,
                        defaultCalendar: false,
                    }),
                    calendar({
                        id: "cal-agent-worker",
                        name: "WorkerA 的日历",
                        ownerPrincipalKind: "agent",
                        ownerPrincipalId: "agent-worker",
                        accessGroup: "agent",
                        writeEvents: false,
                        defaultCalendar: false,
                    }),
                    calendar({
                        id: "cal-agent-long",
                        name: longAgentName,
                        ownerPrincipalKind: "agent",
                        ownerPrincipalId: "agent-long",
                        accessGroup: "agent",
                        writeEvents: false,
                        defaultCalendar: false,
                    }),
                );
            return event();
        }) as never);

        const view = await mountView();
        const agents = view.get('[data-testid="calendar-subscription-group-agent"]');

        expect(agents.text()).toContain("Lead 的日历");
        expect(agents.text()).toContain("WorkerA 的日历");
        expect(agents.text()).toContain(longAgentName);
        expect(agents.findAll("[data-calendar-id]")).toHaveLength(3);
        expect(agents.text()).not.toContain("agent calendar");
        expect(
            agents
                .get('[data-testid="calendar-source-cal-agent-long"]')
                .find("span.flex-1")
                .classes(),
        ).not.toContain("truncate");
    });

    it("renders all four effective visibility labels in both locales", async () => {
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?")) return { events: [] };
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars")
                return calendarsResponse(
                    calendar({
                        id: "cal-none",
                        name: "不可见日历",
                        effectiveVisibility: { timeVisibility: "none" },
                    }),
                    calendar({
                        id: "cal-busy",
                        name: "忙闲日历",
                        effectiveVisibility: { timeVisibility: "busy_only" },
                    }),
                    calendar({
                        id: "cal-title",
                        name: "标题日历",
                        effectiveVisibility: { timeVisibility: "time_title" },
                    }),
                    calendar({
                        id: "cal-full",
                        name: "完整日历",
                        effectiveVisibility: { timeVisibility: "full_details" },
                    }),
                );
            return event();
        }) as never);

        const view = await mountView();
        const labels = () =>
            ["cal-none", "cal-busy", "cal-title", "cal-full"].map((id) =>
                view.get(`[data-testid="calendar-source-visibility-${id}"]`).text(),
            );

        expect(labels()).toEqual(["不可见", "仅忙闲", "时间与标题", "完整详情"]);
        i18n.global.locale.value = "en";
        await nextTick();
        expect(labels()).toEqual([
            "Not visible",
            "Availability only",
            "Time and title",
            "Full details",
        ]);
    });

    it("shows a calendars load error and does not fall back to events", async () => {
        mockedRequest.mockImplementation((async (path: string) => {
            if (path === "/calendar/calendars") throw new Error("calendar list offline");
            if (path.startsWith("/calendar/events?")) return { events: [event()] };
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            return event();
        }) as never);

        const view = await mountView();
        const error = view.get('[data-testid="calendar-error"]');
        expect(error.text()).toContain("日历订阅加载失败");
        expect(view.find('[data-testid="calendar-tab-schedule"]').exists()).toBe(false);
        expect(view.find('[data-testid="calendar-event-evt-1"]').exists()).toBe(false);
    });

    it("shows an error when an event has no calendarId", async () => {
        mockedRequest.mockImplementation((async (path: string) => {
            if (path === "/calendar/calendars") return calendarsResponse(calendar({ id: "cal-1" }));
            if (path.startsWith("/calendar/events?"))
                return { events: [event({ calendarId: undefined })] };
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            return event();
        }) as never);

        const view = await mountView();
        expect(view.get('[data-testid="calendar-error"]').text()).toContain("事件缺少所属日历");
        expect(view.find('[data-testid="calendar-event-evt-1"]').exists()).toBe(false);
    });

    it("filters by calendarId, keeps other calendars, and persists the toggle", async () => {
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?"))
                return {
                    events: [
                        event({ id: "mine-evt", calendarId: "cal-mine", title: "我的事件" }),
                        event({
                            id: "peer-evt",
                            calendarId: "cal-member",
                            ownerUserId: "user-2",
                            title: "同事事件",
                        }),
                    ],
                };
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars")
                return calendarsResponse(
                    calendar({ id: "cal-mine", name: "我的" }),
                    calendar({
                        id: "cal-member",
                        name: "同事日历",
                        ownerPrincipalId: "user-2",
                        accessGroup: "member",
                        writeEvents: false,
                        defaultCalendar: false,
                    }),
                );
            return event();
        }) as never);

        const view = await mountView();
        await view.get('[data-testid="calendar-layout-list"]').trigger("click");
        await flushPromises();
        expect(view.find('[data-testid="calendar-event-mine-evt"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-event-peer-evt"]').exists()).toBe(true);

        const peerToggle = view.get(
            '[data-testid="calendar-subscription-group-member"] [data-testid="calendar-source-cal-member"]',
        );
        await peerToggle.trigger("click");
        expect(view.find('[data-testid="calendar-event-mine-evt"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-event-peer-evt"]').exists()).toBe(false);
        expect(localStorage.length).toBeGreaterThan(0);

        view.unmount();
        const reloaded = await mountView();
        await reloaded.get('[data-testid="calendar-layout-list"]').trigger("click");
        await flushPromises();
        expect(reloaded.find('[data-testid="calendar-event-mine-evt"]').exists()).toBe(true);
        expect(reloaded.find('[data-testid="calendar-event-peer-evt"]').exists()).toBe(false);
        expect(
            reloaded
                .get(
                    '[data-testid="calendar-subscription-group-member"] [data-testid="calendar-source-cal-member"]',
                )
                .attributes("aria-pressed"),
        ).toBe("false");
    });

    it("restores a member filter from members= together with status=", async () => {
        setRouteQuery({
            workspaceId: "ws-1",
            anchor: "2026-12-02",
            members: "user-2",
            status: "proposed",
        });
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?"))
                return {
                    events: [
                        event({
                            id: "mine-proposed",
                            calendarId: "cal-mine",
                            ownerUserId: "user-1",
                            status: "proposed",
                            title: "我的待确认",
                        }),
                        event({
                            id: "peer-proposed",
                            calendarId: "cal-member",
                            ownerUserId: "user-2",
                            status: "proposed",
                            title: "同事待确认",
                        }),
                    ],
                };
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars")
                return calendarsResponse(
                    calendar({ id: "cal-mine", name: "我的" }),
                    calendar({
                        id: "cal-member",
                        name: "同事日历",
                        ownerPrincipalId: "user-2",
                        accessGroup: "member",
                        writeEvents: false,
                        defaultCalendar: false,
                    }),
                );
            return event();
        }) as never);

        const view = await mountView();
        await view.get('[data-testid="calendar-layout-list"]').trigger("click");
        await flushPromises();
        expect(view.find('[data-testid="calendar-event-mine-proposed"]').exists()).toBe(false);
        expect(view.find('[data-testid="calendar-event-peer-proposed"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-member-desktop-user-2"]').exists()).toBe(true);
        expect(
            view.get('[data-testid="calendar-member-desktop-user-2"]').attributes("aria-pressed"),
        ).toBe("true");
        await view.get('[data-testid="calendar-member-desktop-user-2"]').trigger("click");
        const query = replaceSpy.mock.calls.at(-1)?.[0]?.query as Record<string, unknown>;
        expect(query).not.toHaveProperty("members");
        expect(query.status).toBe("proposed");
    });
});
