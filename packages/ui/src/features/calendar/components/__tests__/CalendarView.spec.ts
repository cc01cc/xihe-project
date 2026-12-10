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

describe("CalendarView", () => {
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

    it("posts a create event with the selected writable calendarId", async () => {
        mockedRequest.mockImplementation((async (path: string) => {
            if (path.startsWith("/calendar/events?")) return { events: [event()] };
            if (path.includes("/calendar/availability?")) return { blocks: [] };
            if (path === "/calendar/calendars")
                return calendarsResponse(
                    calendar({ id: "cal-default", name: "默认" }),
                    calendar({
                        id: "cal-write",
                        name: "可写",
                        defaultCalendar: false,
                    }),
                    calendar({
                        id: "cal-readonly",
                        name: "只读",
                        writeEvents: false,
                        defaultCalendar: false,
                    }),
                );
            return event();
        }) as never);

        const view = await mountView();
        const createCalendar = view.get('[data-testid="calendar-create-calendar"]');
        const optionValues = createCalendar
            .findAll("option")
            .map((option) => option.attributes("value"));
        expect(new Set(optionValues)).toEqual(new Set(["cal-default", "cal-write"]));
        expect(optionValues).not.toContain("cal-readonly");
        await createCalendar.setValue("cal-write");
        await view.get('[data-testid="calendar-sidebar-new"]').trigger("click");
        await view.get('[data-testid="calendar-form-title"]').setValue("写入测试");
        await view.get('[data-testid="calendar-event-form"]').trigger("submit");
        await flushPromises();
        const create = mockedRequest.mock.calls.find(([path]) => path === "/calendar/events");
        expect(create?.[1]).toEqual(
            expect.objectContaining({
                method: "POST",
                body: expect.stringContaining('"calendarId":"cal-write"'),
            }),
        );
        expect(view.find('[data-testid="calendar-source-cal-readonly"]').exists()).toBe(true);
    });

    it("keeps the mobile sidebar compact while preserving desktop calendars", async () => {
        const view = await mountView();

        expect(view.find('[data-testid="calendar-add"]').exists()).toBe(false);
        expect(view.find('[data-testid="calendar-sidebar-today-mobile"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-sidebar-new"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-mini-month"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-subscription-group-personal"]').exists()).toBe(
            true,
        );
        expect(view.find('[data-testid="calendar-subscription-group-agent"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-subscription-group-member"]').exists()).toBe(true);
    });
});
