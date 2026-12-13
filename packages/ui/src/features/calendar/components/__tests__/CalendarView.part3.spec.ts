import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { reactive } from "vue";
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

describe("CalendarView (part 3/3)", () => {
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
