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

function identityVariables(element: { attributes(name: string): string | undefined }) {
    const style = element.attributes("style") ?? "";
    return Object.fromEntries(
        [...style.matchAll(/(--calendar-identity-[\w-]+):\s*([^;]+)/g)].map(([, name, value]) => [
            name!,
            value!.trim(),
        ]),
    );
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

describe("CalendarView (part 1/3)", () => {
    it("offers a reachable month layout and whole-hour scroll on a 390 viewport", async () => {
        const original = window.matchMedia;
        window.matchMedia = vi.fn<(query: string) => MediaQueryList>(() => ({
            matches: true,
            media: "(max-width: 1023px)",
            onchange: null,
            addEventListener: () => undefined,
            removeEventListener: () => undefined,
            addListener: () => undefined,
            removeListener: () => undefined,
            dispatchEvent: () => false,
        })) as never;
        try {
            setRouteQuery({ workspaceId: "ws-1", anchor: "2026-12-02" });
            const view = await mountView();

            expect(view.get('[data-testid="calendar-page"]').attributes("data-compact")).toBe(
                "true",
            );
            await view.get('[data-testid="calendar-layout-month"]').trigger("click");
            await flushPromises();
            expect(view.find('[data-testid="calendar-month-view"]').exists()).toBe(true);
            expect(view.find('[data-testid="calendar-month-grid-frame"]').exists()).toBe(true);
            expect(view.find('[data-testid="calendar-mini-month"]').exists()).toBe(true);
            const row = view
                .get('[data-testid="calendar-month-view"]')
                .attributes("data-first-visible-row");
            expect(Number(row)).toBeGreaterThanOrEqual(0);
            expect(Number(row)).toBeLessThanOrEqual(5);
            const cells = view.findAll('[data-testid^="calendar-month-day-"]');
            expect(cells.length).toBe(42);
        } finally {
            window.matchMedia = original;
        }
    });

    it("keeps month/week initial scroll on whole-hour rows", async () => {
        setRouteQuery({ workspaceId: "ws-1", anchor: "2026-12-02" });
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?")) {
                return {
                    events: [
                        event({
                            startsAt: "2026-12-02T01:30:00Z",
                            endsAt: "2026-12-02T02:30:00Z",
                        }),
                    ],
                };
            }
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars") return calendarsResponse(calendarFor(event()));
            return event();
        }) as never);

        const view = await mountView();

        expect(view.get('[data-testid="calendar-month-grid-frame"]').classes()).toContain(
            "relative",
        );
        expect(
            view.get('[data-testid="calendar-month-day-2026-12-02"]').attributes("data-today"),
        ).toBe("false");
        await view.get('[data-testid="calendar-layout-week"]').trigger("click");
        await flushPromises();
        const minute = Number(
            view.get('[data-testid="calendar-week-view"]').attributes("data-initial-minute"),
        );
        expect(minute % 60).toBe(0);
    });

    it("colors month chips by calendar identity and uses status line style", async () => {
        setRouteQuery({ workspaceId: "ws-1", anchor: "2026-12-02" });
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?")) {
                return {
                    events: [
                        event({
                            id: "cancelled-chip",
                            status: "cancelled",
                            title: "Cancelled chip",
                        }),
                        event({
                            id: "proposed-chip",
                            status: "proposed",
                            title: "Proposed chip",
                        }),
                        event({
                            id: "agent-identity-chip",
                            creatorType: "agent",
                            createdByAgentPrincipalId: "agent-2",
                            startsAt: "2026-12-03T01:00:00Z",
                            endsAt: "2026-12-03T02:00:00Z",
                            title: "Agent identity chip",
                        }),
                    ],
                };
            }
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars") return calendarsResponse(calendarFor(event()));
            return event();
        }) as never);

        const view = await mountView();
        const cancelled = view.get(
            '[data-testid="calendar-month-event-2026-12-02-cancelled-chip"]',
        );
        const proposed = view.get('[data-testid="calendar-month-event-2026-12-02-proposed-chip"]');

        expect(cancelled.attributes("aria-label")).toContain("已取消");
        expect(proposed.attributes("aria-label")).toContain("待接受");
        expect(cancelled.classes()).toContain("line-through");
        expect(proposed.classes()).toContain("border-dashed");
        expect(
            view.get('[data-testid="calendar-month-event-mark-2026-12-02-cancelled-chip"]').text(),
        ).toBe("✕");
        expect(
            view.get('[data-testid="calendar-month-event-mark-2026-12-02-proposed-chip"]').text(),
        ).toBe("○");
        const identityColorClasses =
            /(?:^|\s)(?:bg|border|text)-(?:sky|emerald|amber|violet|rose|cyan|lime|orange|teal)(?:-|\/|$)/;
        expect(cancelled.classes().join(" ")).not.toMatch(identityColorClasses);
        expect(proposed.classes().join(" ")).not.toMatch(identityColorClasses);
        expect(identityVariables(cancelled)).toEqual(identityVariables(proposed));

        const otherIdentity = view.get(
            '[data-testid="calendar-month-event-2026-12-03-agent-identity-chip"]',
        );
        expect(otherIdentity.classes().join(" ")).not.toMatch(identityColorClasses);
        expect(identityVariables(otherIdentity)["--calendar-identity-background"]).not.toBe(
            identityVariables(proposed)["--calendar-identity-background"],
        );

        await proposed.trigger("click");
        expect(view.get('[data-testid="calendar-grid-selected"]').text()).toContain(
            "Proposed chip",
        );
    });

    it("日历读面 pending 时使用共享 LoadingSurface，完成后恢复事件内容", async () => {
        let resolveEvents!: (value: { events: CalendarEventRow[] }) => void;
        mockedRequest.mockImplementation(((path: string) => {
            if (path.startsWith("/calendar/events?")) {
                return new Promise<{ events: CalendarEventRow[] }>((resolve) => {
                    resolveEvents = resolve;
                });
            }
            if (path.includes("/calendar/availability?")) {
                return Promise.resolve({ blocks: [] });
            }
            return Promise.resolve(event());
        }) as never);

        wrapper = mount(CalendarView, { global: { plugins: [i18n] } });
        await nextTick();
        await nextTick();

        const loading = wrapper.get('[data-testid="calendar-loading"]');
        expect(loading.attributes("role")).toBe("status");
        expect(loading.find('[data-motion-state="running"]').exists()).toBe(true);

        resolveEvents({ events: [event()] });
        await flushPromises();
        expect(wrapper.find('[data-testid="calendar-loading"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="calendar-month-view"]').exists()).toBe(true);
    });

    it("keeps a single focusable main landmark for the calendar page", async () => {
        const view = await mountView();

        expect(view.findAll("#main-content")).toHaveLength(1);
        expect(view.get("#main-content").element.tagName).toBe("MAIN");
        expect(view.get("#main-content").attributes("tabindex")).toBe("-1");
    });

    it("renders calendar chrome, status, and actions in English", async () => {
        i18n.global.locale.value = "en";
        setRouteQuery({ workspaceId: "ws-1", anchor: "2026-12-02" });
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?")) {
                return {
                    events: [
                        event({
                            status: "proposed",
                            title: "Roadmap review",
                            availability: "busy",
                            disturbance: "async",
                            agentQuestionPolicy: "allowed",
                            visibility: "private",
                        }),
                    ],
                };
            }
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars") return calendarsResponse(calendarFor(event()));
            return event();
        }) as never);

        const view = await mountView();
        const page = view.get('[data-testid="calendar-page"]');

        expect(page.get("h1").text()).toContain("Calendar");
        expect(view.get('[data-testid="calendar-layout-list"]').text()).toBe("List");
        expect(view.get('[data-testid="calendar-layout-week"]').text()).toBe("Week");
        expect(view.get('[data-testid="calendar-layout-month"]').text()).toBe("Month");
        expect(view.get('[data-testid="calendar-layout-month"]').attributes("aria-pressed")).toBe(
            "true",
        );
        expect(view.get('[data-testid="calendar-period-label"]').text()).toContain("December 2026");
        await view.get('[data-testid="calendar-layout-list"]').trigger("click");
        await flushPromises();
        const card = view.get('[data-testid="calendar-event-evt-1"]');
        expect(card.text()).toContain("Proposed");
        expect(card.text()).toContain("Busy");
        expect(card.text()).toContain("Async");
        expect(card.text()).toContain("Questions allowed");
        expect(card.text()).toContain("Private");
        expect(card.text()).toContain("Accept");
        expect(view.get('[data-testid="calendar-mini-month"] h3').text()).toContain(
            "December 2026",
        );
        expect(page.text()).not.toContain("workspaceNav.calendarPage");
        expect(page.text()).not.toMatch(/\p{Script=Han}/u);
    });

    it("keeps the schedule month layout when a date is selected", async () => {
        setRouteQuery({ workspaceId: "ws-1", anchor: "2026-12-02" });
        const view = await mountView();

        await view.get('[data-testid="calendar-month-date-2026-12-02"]').trigger("click");
        await flushPromises();

        expect(view.get('[data-testid="calendar-layout-month"]').attributes("aria-pressed")).toBe(
            "true",
        );
        expect(view.find('[data-testid="calendar-month-view"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-week-layout"]').exists()).toBe(false);
        expect(
            view.get('[data-testid="calendar-month-date-2026-12-02"]').attributes("aria-current"),
        ).toBe("date");
    });

    it("accepts a proposed occurrence and keeps the team view detail-masked", async () => {
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?")) {
                return {
                    events: [
                        event({
                            status: "proposed",
                            creatorType: "agent",
                            title: "Agent 提议的评审",
                        }),
                    ],
                };
            }
            if (path.includes("/calendar/availability?")) {
                return {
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
            if (path === "/calendar/calendars")
                return calendarsResponse(calendarFor(event({ status: "accepted" })));
            return event({ status: "accepted" });
        }) as never);

        const view = await mountView();
        await view.get('[data-testid="calendar-layout-list"]').trigger("click");
        await flushPromises();
        expect(view.get('[data-testid="calendar-event-evt-1"]').text()).toContain(
            "Agent 提议的评审",
        );
        expect(view.find('[data-testid="calendar-subscription-group-personal"]').exists()).toBe(
            true,
        );
        // 团队忙闲只在网格/mini-month 里以匿名时间块表达；标题与参与者不得进入 DOM。
        expect(view.html()).not.toContain("私密评审");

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

    it("switches to actual records and opens a form whose outcome is optional", async () => {
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.includes("view=actual")) {
                return {
                    events: [
                        event({
                            id: "actual-1",
                            view: "actual",
                            status: "confirmed",
                            title: "参加架构评审",
                            conclusion: "确认方案边界并留下跟进项",
                            linkedRunId: "run-1",
                            actualSource: "linked_run",
                            confirmedByUserId: "user-1",
                            confirmedAt: "2026-12-02T02:00:00Z",
                        }),
                    ],
                };
            }
            if (path.startsWith("/calendar/events?")) {
                return { events: [event()] };
            }
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars") return calendarsResponse(calendarFor(event()));
            return event();
        }) as never);

        const view = await mountView();
        await view.get('[data-testid="calendar-tab-actual"]').trigger("mousedown");
        await flushPromises();

        expect(
            mockedRequest.mock.calls.some(([path]) => String(path).includes("view=actual")),
        ).toBe(true);
        expect(
            view.get('[data-testid="calendar-actual-layout-month"]').attributes("aria-pressed"),
        ).toBe("true");
        expect(view.find('[data-testid="calendar-actual-layout-week"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-actual-month-layout"]').exists()).toBe(true);
        expect(view.get('[data-testid="calendar-actual-day-detail"]').text()).toContain("实际活动");
        expect(view.find('[data-testid="calendar-day-peek"]').exists()).toBe(false);
        const legend = view.get('[data-testid="calendar-source-legend"]');
        expect(legend.text()).toContain("关联运行记录");
        expect(legend.text()).toContain("🔗");
        const monthSource = view.get(
            '[data-testid="calendar-month-event-source-2026-12-02-actual-1"]',
        );
        expect(monthSource.text()).toContain("🔗");
        expect(monthSource.text()).toContain("关联运行记录");
        expect(view.get('[data-testid="calendar-actual-source"]').text()).toBe("关联运行记录");
        expect(view.get('[data-testid="calendar-event-actual-1"]').text()).toContain(
            "确认方案边界并留下跟进项",
        );
        expect(view.findAll('[data-testid="calendar-event-actual-1"]')).toHaveLength(1);

        await view.get('[data-testid="calendar-sidebar-new"]').trigger("click");
        expect(view.get('[data-testid="calendar-event-form"]').text()).toContain(
            "保存后立即进入实际视图",
        );
        expect(view.find('[data-testid="calendar-form-conclusion"]').exists()).toBe(true);
        expect(view.get('[data-testid="calendar-form-conclusion-hint"]').text()).toContain(
            "可留空；保存后立即进入实际视图",
        );
        await view.get('[data-testid="calendar-form-title"]').setValue("已完成的巡检");
        await view.get('[data-testid="calendar-event-form"]').trigger("submit");
        expect(
            mockedRequest.mock.calls.some(
                ([path, init]) =>
                    path === "/calendar/events" &&
                    JSON.parse(String(init?.body))?.conclusion === null,
            ),
        ).toBe(true);
    });

    it("labels an unlinked human actual as human confirmed, never as linked run", async () => {
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.includes("view=actual")) {
                return {
                    events: [
                        event({
                            id: "actual-human",
                            view: "actual",
                            status: "confirmed",
                            title: "Manual review",
                            actualSource: "human_confirmed",
                            linkedRunId: null,
                        }),
                    ],
                };
            }
            if (path.startsWith("/calendar/events?")) {
                return { events: [event()] };
            }
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars") return calendarsResponse(calendarFor(event()));
            return event();
        }) as never);

        const view = await mountView();
        await view.get('[data-testid="calendar-tab-actual"]').trigger("mousedown");
        await flushPromises();

        const sources = view.findAll('[data-testid="calendar-actual-source"]');
        expect(sources.map((source) => source.text())).toContain("本人确认");
        expect(sources.map((source) => source.text())).not.toContain("关联运行记录");
    });

    it("keeps the actual month grid when there are no actual records", async () => {
        setRouteQuery({ workspaceId: "ws-1", anchor: "2026-12-02" });
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.includes("view=actual")) return { events: [] };
            if (path.startsWith("/calendar/events?")) return { events: [event()] };
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars") return calendarsResponse(calendarFor(event()));
            return event();
        }) as never);

        const view = await mountView();
        await view.get('[data-testid="calendar-tab-actual"]').trigger("mousedown");
        await flushPromises();

        expect(view.find('[data-testid="calendar-actual-month-layout"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-month-view"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-month-grid"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-empty-actual"]').exists()).toBe(false);
        expect(view.get('[data-testid="calendar-month-view"]').text()).toContain(
            "这个月还没有实际记录",
        );
        const empty = view.get('[data-testid="calendar-month-empty"]');
        expect(empty.classes()).toContain("max-w-3xl");
        expect(view.get('[data-testid="calendar-month-grid-frame"]').classes()).toContain(
            "max-w-7xl",
        );
        const dayCells = view.findAll('[data-testid^="calendar-month-day-"]');
        expect(dayCells.length).toBe(42);
        for (const cell of dayCells) {
            expect(cell.classes()).toContain("min-h-14");
            expect(cell.classes()).toContain("sm:min-h-16");
            expect(cell.classes()).not.toContain("min-h-24");
        }
    });

    it("keeps the actual week grid usable when there are no actual records", async () => {
        setRouteQuery({ workspaceId: "ws-1", anchor: "2026-12-02" });
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.includes("view=actual")) return { events: [] };
            if (path.startsWith("/calendar/events?")) return { events: [event()] };
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars") return calendarsResponse(calendarFor(event()));
            return event();
        }) as never);

        const view = await mountView();
        await view.get('[data-testid="calendar-tab-actual"]').trigger("mousedown");
        await flushPromises();
        await view.get('[data-testid="calendar-actual-layout-week"]').trigger("click");
        await flushPromises();

        expect(view.find('[data-testid="calendar-actual-week-layout"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-week-view"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-empty-actual"]').exists()).toBe(false);
        const weekText = view.get('[data-testid="calendar-week-view"]').text();
        expect(weekText).toContain("这一周还没有实际记录");
        expect(weekText).toContain("记录一条实际活动");
        expect(weekText).not.toContain("还没有安排");
        expect(weekText).not.toContain("新建日程");
    });

    it("keeps the empty actual state in list layout only", async () => {
        setRouteQuery({ workspaceId: "ws-1", anchor: "2026-12-02" });
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.includes("view=actual")) return { events: [] };
            if (path.startsWith("/calendar/events?")) return { events: [event()] };
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars") return calendarsResponse(calendarFor(event()));
            return event();
        }) as never);

        const view = await mountView();
        await view.get('[data-testid="calendar-tab-actual"]').trigger("mousedown");
        await flushPromises();
        await view.get('[data-testid="calendar-actual-layout-list"]').trigger("click");
        await flushPromises();

        expect(view.find('[data-testid="calendar-empty-actual"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-actual-week-layout"]').exists()).toBe(false);
    });

    it("labels Agent-reported, linked-run, and system-observed actual records distinctly", async () => {
        setRouteQuery({ workspaceId: "ws-1", anchor: "2026-12-02" });
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.includes("view=actual")) {
                return {
                    events: [
                        event({
                            id: "actual-agent",
                            view: "actual",
                            status: "confirmed",
                            title: "Agent regression report",
                            conclusion: "Agent ran the regression suite and reported the result.",
                            actualSource: "agent_reported",
                        }),
                        event({
                            id: "actual-run",
                            view: "actual",
                            status: "confirmed",
                            title: "Linked run review",
                            conclusion: "The linked run produced the reviewed change set.",
                            linkedRunId: "run-2",
                            actualSource: "linked_run",
                        }),
                        event({
                            id: "actual-system",
                            view: "actual",
                            status: "confirmed",
                            title: "System observed deployment",
                            conclusion: "Deployment completed and was observed by the system.",
                            actualSource: "system_observed",
                        }),
                    ],
                };
            }
            if (path.startsWith("/calendar/events?")) return { events: [event()] };
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars") return calendarsResponse(calendarFor(event()));
            return event();
        }) as never);

        const view = await mountView();
        await view.get('[data-testid="calendar-tab-actual"]').trigger("mousedown");
        await flushPromises();

        const sources = view.findAll('[data-testid="calendar-actual-source"]');
        expect(sources.map((source) => source.text())).toEqual(
            expect.arrayContaining(["智能体上报", "关联运行记录", "系统观测"]),
        );
        const legend = view.get('[data-testid="calendar-source-legend"]');
        expect(legend.text()).toContain("↗");
        expect(legend.text()).toContain("🔗");
        expect(legend.text()).toContain("⚙");
        expect(view.get('[data-testid="calendar-actual-day-detail"]').text()).toContain(
            "Agent regression report",
        );
        expect(view.get('[data-testid="calendar-actual-day-detail"]').text()).toContain(
            "Linked run review",
        );
        expect(view.get('[data-testid="calendar-actual-day-detail"]').text()).toContain(
            "System observed deployment",
        );
    });
});
