import type { Page } from "@playwright/test";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS } from "../timeouts";
import { MOCK_WORKSPACE_ID, setupMockAuth } from "./helpers/auth";
import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";

/**
 * task-1752：日历安排视图的周/月读模型。
 *
 * 固定锚点 `2026-12-02` 落在周三；月格以周一为起点 ⇒ 12 月 2 日始终在第二行第三列。
 * 事件按本地墙上日历日裁切，跨日事件必须在两天各出现一段，且带延续标记。
 */
const ANCHOR = "2026-12-02";
const CALENDAR_ID = "cal-task1752";
const anchorNoon = (dayOffset = 0): Date => new Date(2026, 11, 2 + dayOffset, 12, 0, 0);
const todayNoon = (dayOffset = 0): Date => {
    const now = new Date();
    return new Date(now.getFullYear(), now.getMonth(), now.getDate() + dayOffset, 12, 0, 0);
};

interface CalendarEventSeed {
    id: string;
    title: string;
    startsAt: string;
    endsAt: string;
    view?: "schedule" | "actual";
    status?: "proposed" | "accepted" | "declined" | "cancelled" | "confirmed";
    actualSource?: "human_confirmed" | "agent_reported" | "linked_run" | "system_observed" | null;
    conclusion?: string | null;
}

function eventRow(seed: CalendarEventSeed): Record<string, unknown> {
    return {
        workspaceId: MOCK_WORKSPACE_ID,
        calendarId: CALENDAR_ID,
        ownerUserId: "user-1",
        creatorType: "human",
        createdByUserId: "user-1",
        createdByAgentPrincipalId: null,
        view: "schedule",
        status: "accepted",
        description: null,
        timezone: "Asia/Singapore",
        availability: "busy",
        disturbance: "async",
        agentQuestionPolicy: "allowed",
        visibility: "private",
        effectiveVisibility: { timeVisibility: "full_details" },
        occurrenceKey: `task1752:${seed.id}`,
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
        ...seed,
    };
}

async function stubCalendar(
    page: Page,
    events: CalendarEventSeed[] = [],
    options: { withWorkspace?: boolean; failEvents?: boolean } = {},
): Promise<void> {
    await setupMockAuth(page);
    await page.route(/\/api\/v1\/calendar\/calendars(\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") {
            await route.fulfill({ status: 405, contentType: "application/json", body: "{}" });
            return;
        }
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                calendars: [
                    {
                        id: CALENDAR_ID,
                        name: "Task 1752",
                        ownerPrincipalKind: "human",
                        ownerPrincipalId: "user-1",
                        workspaceId: options.withWorkspace ? MOCK_WORKSPACE_ID : null,
                        accessGroup: "mine",
                        effectiveVisibility: { timeVisibility: "full_details" },
                        writeEvents: true,
                        defaultCalendar: true,
                        status: "active",
                    },
                ],
            }),
        });
    });
    await page.route(/\/api\/v1\/calendar\/events(\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") {
            await route.fulfill({ status: 405, contentType: "application/json", body: "{}" });
            return;
        }
        if (options.failEvents) {
            await route.fulfill({
                status: 500,
                contentType: "application/problem+json",
                body: JSON.stringify({ code: "CALENDAR_UNAVAILABLE", detail: "boom" }),
            });
            return;
        }
        const url = new URL(route.request().url());
        const view = url.searchParams.get("view");
        const visible = view
            ? events.filter((event) => (event.view ?? "schedule") === view)
            : events;
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ events: visible.map(eventRow) }),
        });
    });
    await page.route(
        /\/api\/v1\/workspaces\/[^/]+\/calendar\/availability(\?.*)?$/,
        async (route) => {
            if (!options.withWorkspace) {
                await route.fulfill({ status: 404, contentType: "application/json", body: "{}" });
                return;
            }
            const from = new Date(anchorNoon(-1)).toISOString();
            const to = new Date(anchorNoon(2)).toISOString();
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    blocks: [
                        {
                            ownerUserId: "user-2",
                            startsAt: from,
                            endsAt: to,
                            availability: "busy",
                            masked: true,
                        },
                    ],
                }),
            });
        },
    );
}

async function openCalendar(
    page: Page,
    options: { withWorkspace?: boolean; anchor?: string | null; focus?: string } = {},
): Promise<void> {
    const query = new URLSearchParams();
    if (options.withWorkspace) query.set("workspaceId", MOCK_WORKSPACE_ID);
    if (options.anchor !== null) query.set("anchor", options.anchor ?? ANCHOR);
    if (options.focus) query.set("focus", options.focus);
    const suffix = query.size > 0 ? `?${query.toString()}` : "";
    await page.goto(`/calendar${suffix}`, { waitUntil: "load" });
    await expect(page.getByTestId("calendar-page")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await expect(page.locator("#main-content")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await expect(page.getByTestId("calendar-layout-list")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
}

async function switchLayout(page: Page, layout: "week" | "month"): Promise<void> {
    await page.getByTestId(`calendar-layout-${layout}`).click({ timeout: ACTION_TIMEOUT_MS });
    await expect(page.getByTestId(`calendar-${layout}-view`)).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
}

async function expectNoHorizontalOverflow(page: Page, selector: string): Promise<void> {
    const metrics = await page.evaluate((sel) => {
        const el = sel === "html" ? document.documentElement : document.querySelector(sel);
        if (!el) return null;
        let widest = { tag: "", cls: "", width: 0 };
        for (const child of Array.from(el.querySelectorAll("*"))) {
            const box = child.getBoundingClientRect();
            if (box.width > widest.width) {
                widest = {
                    tag: child.tagName.toLowerCase(),
                    cls: (child.getAttribute("class") ?? "").slice(0, 80),
                    width: Math.round(box.width),
                };
            }
        }
        return { scrollWidth: el.scrollWidth, clientWidth: el.clientWidth, widest };
    }, selector);
    expect(metrics, `找不到 ${selector}`).not.toBeNull();
    if (!metrics) return;
    expect(
        metrics.scrollWidth,
        `${selector} 横向溢出：scrollWidth=${metrics.scrollWidth} clientWidth=${metrics.clientWidth}` +
            `；最宽子元素 <${metrics.widest.tag} class="${metrics.widest.cls}"> ${metrics.widest.width}px`,
    ).toBeLessThanOrEqual(metrics.clientWidth + 1);
}

test.describe("task-1752 calendar week/month read model", () => {
    test.use({ viewport: { width: 1440, height: 900 } });

    test("renders calendar chrome, status, and actions in English", async ({ page }) => {
        await stubCalendar(
            page,
            [
                {
                    id: "evt-en",
                    title: "Roadmap review",
                    startsAt: "2026-12-02T01:00:00Z",
                    endsAt: "2026-12-02T02:00:00Z",
                },
            ],
            { withWorkspace: true },
        );
        await page.addInitScript(() => localStorage.setItem("xihe-language", "en"));
        await openCalendar(page, { withWorkspace: true });

        const calendar = page.getByTestId("calendar-page");
        await expect(calendar.locator("h1")).toContainText("Calendar");
        await expect(page.getByTestId("calendar-layout-list")).toHaveText("List");
        await expect(page.getByTestId("calendar-layout-week")).toHaveText("Week");
        await expect(page.getByTestId("calendar-layout-month")).toHaveText("Month");
        await expect(page.getByTestId("calendar-mini-month")).toHaveAttribute(
            "aria-label",
            "Month calendar",
        );
        await page.getByTestId("calendar-layout-list").click({ timeout: ACTION_TIMEOUT_MS });
        const card = page.getByTestId("calendar-event-evt-en");
        await expect(card).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(card).toContainText("Accepted");
        await expect(card).toContainText("Busy");
        await expect(card).toContainText("Async");
        await expect(card).toContainText("Questions allowed");
        await expect(card).toContainText("Private");
        await expect(calendar).not.toContainText("workspaceNav.calendarPage");
        await expect(calendar).not.toContainText(/\p{Script=Han}/u);
    });

    test("switches week/month and keeps the month layout after a date click", async ({ page }) => {
        await stubCalendar(
            page,
            [
                {
                    id: "evt-single",
                    title: "单日评审",
                    startsAt: "2026-12-02T01:00:00Z",
                    endsAt: "2026-12-02T02:00:00Z",
                },
                {
                    id: "evt-cross",
                    title: "跨日上线",
                    startsAt: "2026-12-02T15:00:00Z",
                    endsAt: "2026-12-04T03:00:00Z",
                },
            ],
            { withWorkspace: true },
        );
        await openCalendar(page, { withWorkspace: true });

        await switchLayout(page, "week");
        await expect(page.getByTestId("calendar-mini-month")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("calendar-period-label")).toContainText("2026年12月");
        await expect(page.getByTestId("calendar-week-day-2026-12-02")).toContainText("2");
        await expect(page.getByTestId("calendar-week-event-evt-single-2026-12-02")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("calendar-week-event-evt-cross-2026-12-02")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("calendar-week-event-evt-cross-2026-12-03")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("calendar-week-event-evt-cross-2026-12-04")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("calendar-week-event-evt-cross-2026-12-02")).toHaveAttribute(
            "data-continues-after",
            "true",
        );
        await expect(page.getByTestId("calendar-week-busy-user-2-2026-12-02")).toBeVisible();
        await expect(page.getByTestId("calendar-week-busy-user-2-2026-12-02")).not.toContainText(
            "单日评审",
        );

        await switchLayout(page, "month");
        await expect(page.getByTestId("calendar-month-day-2026-12-02")).toContainText("单日评审");
        await expect(page.getByTestId("calendar-month-day-2026-12-02")).toContainText("跨日上线");

        await page.getByTestId("calendar-month-date-2026-12-03").click({
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(page.getByTestId("calendar-layout-month")).toHaveAttribute(
            "aria-pressed",
            "true",
        );
        await expect(page.getByTestId("calendar-month-view")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("calendar-week-view")).toHaveCount(0);
        await expect(page.getByTestId("calendar-month-date-2026-12-03")).toHaveAttribute(
            "aria-current",
            "date",
        );
        await expect(page.getByTestId("calendar-day-peek")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
    });

    test("resolves an actual focus target before choosing the initial view", async ({ page }) => {
        const startsAt = todayNoon().toISOString();
        const endsAt = new Date(todayNoon().getTime() + 60 * 60 * 1000).toISOString();
        await stubCalendar(
            page,
            [
                {
                    id: "evt-actual-focus",
                    title: "Agent regression review",
                    startsAt,
                    endsAt,
                    view: "actual",
                    status: "confirmed",
                    actualSource: "agent_reported",
                    conclusion: "Regression suite completed with no new failures.",
                },
            ],
            { withWorkspace: true },
        );
        await page.goto(
            `/calendar?workspaceId=${encodeURIComponent(MOCK_WORKSPACE_ID)}&focus=${encodeURIComponent("calendar:evt-actual-focus")}`,
            { waitUntil: "load" },
        );
        await expect(page.getByTestId("calendar-page")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });

        await expect(page.getByTestId("calendar-tab-actual")).toHaveAttribute(
            "aria-selected",
            "true",
        );
        const selected = page.getByTestId("calendar-actual-grid-selected");
        await expect(selected).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(selected).toContainText("Agent regression review");
        await expect(selected.getByTestId("calendar-actual-source")).toHaveText("智能体上报");
    });

    test("keeps empty and error states distinct in every schedule layout", async ({ page }) => {
        await stubCalendar(page, [], { withWorkspace: false });
        await openCalendar(page, { withWorkspace: false, anchor: null });

        await switchLayout(page, "week");
        await expect(page.getByTestId("calendar-week-view")).toContainText("这一周还没有安排");
        const sidebar = page.getByTestId("calendar-sidebar");
        await expect(sidebar.getByTestId("calendar-subscription-group-personal")).toContainText(
            "Task 1752",
        );
        await expect(sidebar.getByTestId("calendar-subscription-group-agent")).toContainText(
            "暂无可见日历",
        );
        await expect(sidebar.getByTestId("calendar-subscription-group-member")).toContainText(
            "暂无可见日历",
        );
        await expect(page.locator('[data-testid^="calendar-week-busy-"]')).toHaveCount(0);
        await expect(page.getByTestId("calendar-week-event-evt-single-2026-12-02")).toHaveCount(0);

        await switchLayout(page, "month");
        await expect(page.getByTestId("calendar-month-view")).toContainText("这个月还没有安排");
    });

    test("switches schedule layouts from the keyboard", async ({ page }) => {
        await stubCalendar(page, [], { withWorkspace: false });
        await openCalendar(page, { withWorkspace: false, anchor: null });

        const month = page.getByTestId("calendar-layout-month");
        await month.focus();
        await page.keyboard.press("ArrowRight");
        await expect(page.getByTestId("calendar-layout-list")).toBeFocused();

        await page.keyboard.press("ArrowRight");
        await expect(page.getByTestId("calendar-week-view")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("calendar-layout-week")).toBeFocused();

        await page.keyboard.press("ArrowRight");
        await expect(page.getByTestId("calendar-month-view")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("calendar-layout-month")).toBeFocused();

        await page.keyboard.press("ArrowLeft");
        await expect(page.getByTestId("calendar-week-view")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
    });

    test.describe("calendar error path", () => {
        // This case deliberately stubs a calendar 500; the shared page-failure gate must still
        // reject every unrelated failure. Allow only the endpoint the test itself breaks.
        test.use({
            mockAllow: [...DEFAULT_MOCK_ALLOW, String.raw`calendar/events`],
        });

        test("shows a calendar error instead of an empty grid when loading fails", async ({
            page,
        }) => {
            await stubCalendar(page, [], { failEvents: true });
            // openCalendar() calls the request endpoint; it would fire a second 500 and wait for a
            // layout control that the error state deliberately replaces. Navigate directly instead.
            await page.goto(`/calendar?anchor=${ANCHOR}`, { waitUntil: "load" });
            await expect(page.getByTestId("calendar-page")).toBeVisible({
                timeout: EXPECT_TIMEOUT_MS,
            });

            await expect(page.getByTestId("calendar-error")).toBeVisible({
                timeout: EXPECT_TIMEOUT_MS,
            });
            await expect(page.getByTestId("calendar-error")).toContainText("日历加载失败");
            await expect(page.getByTestId("calendar-week-view")).toHaveCount(0);
            await expect(page.getByTestId("calendar-month-view")).toHaveCount(0);
        });
    });
});

test.describe("task-1815 mobile calendar readability", () => {
    test.use({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2 });

    test("uses a readable agenda and keeps source filters reachable", async ({ page }) => {
        await stubCalendar(
            page,
            [
                {
                    id: "evt-mobile-agenda",
                    title: "Final release readiness review with the full project team",
                    startsAt: "2026-12-02T05:00:00Z",
                    endsAt: "2026-12-02T06:00:00Z",
                },
            ],
            { withWorkspace: true },
        );
        await page.goto(
            `/calendar?workspaceId=${encodeURIComponent(MOCK_WORKSPACE_ID)}&anchor=${ANCHOR}`,
            { waitUntil: "load" },
        );

        await expect(page.getByTestId("calendar-page")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expectNoHorizontalOverflow(page, "html");
        await expect(page.getByTestId("calendar-mobile-agenda")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("calendar-month-grid")).toHaveCount(0);
        const monthLayout = page.getByTestId("calendar-layout-month");
        await expect(monthLayout).toBeVisible();

        const event = page.getByTestId("calendar-event-evt-mobile-agenda");
        await expect(event).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(event).toContainText(
            "Final release readiness review with the full project team",
        );
        await expect(page.getByTestId("calendar-sidebar-sources-mobile")).toBeVisible();
        await page.getByTestId("calendar-sidebar-sources-mobile").click({
            timeout: ACTION_TIMEOUT_MS,
        });
        const sources = page.getByTestId("calendar-sources-sheet");
        await expect(sources).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        const personal = sources.getByTestId(`calendar-source-${CALENDAR_ID}`);
        await expect(personal).toHaveAttribute("aria-pressed", "true");
        await personal.click({ timeout: ACTION_TIMEOUT_MS });
        await expect(event).toHaveCount(0);
        await personal.click({ timeout: ACTION_TIMEOUT_MS });
        await expect(event).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });

        await page.keyboard.press("Escape");
        await monthLayout.click({ timeout: ACTION_TIMEOUT_MS });
        await expect(page.getByTestId("calendar-month-grid")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await page.getByTestId("calendar-layout-list").click({ timeout: ACTION_TIMEOUT_MS });
        await expect(page.getByTestId("calendar-mobile-agenda")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
    });

    test("keeps an actual record's title and source readable on mobile", async ({ page }) => {
        await stubCalendar(
            page,
            [
                {
                    id: "evt-mobile-actual",
                    title: "Agent completed the production smoke test",
                    startsAt: "2026-12-02T05:00:00Z",
                    endsAt: "2026-12-02T06:00:00Z",
                    view: "actual",
                    status: "confirmed",
                    actualSource: "agent_reported",
                    conclusion: "All smoke checks passed.",
                },
            ],
            { withWorkspace: true },
        );
        await page.goto(
            `/calendar?workspaceId=${encodeURIComponent(MOCK_WORKSPACE_ID)}&anchor=${ANCHOR}`,
            { waitUntil: "load" },
        );
        await expect(page.getByTestId("calendar-page")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });

        await page.getByTestId("calendar-tab-actual").click({ timeout: ACTION_TIMEOUT_MS });
        await expect(page.getByTestId("calendar-mobile-actual-agenda")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("calendar-month-grid")).toHaveCount(0);
        const event = page.getByTestId("calendar-event-evt-mobile-actual");
        await expect(event).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(event).toContainText("Agent completed the production smoke test");
        await expect(event.getByTestId("calendar-actual-source")).toHaveText("智能体上报");
        await expect(page.getByTestId("calendar-sidebar-sources-mobile")).toBeVisible();
    });
});

for (const viewport of [
    { width: 1440, height: 900 },
    { width: 1920, height: 1080 },
] as const) {
    test.describe(`task-1752 ${viewport.width}×${viewport.height} no horizontal overflow`, () => {
        test.use({ viewport });

        test("week and month grids stay inside the page", async ({ page }) => {
            await stubCalendar(
                page,
                [
                    {
                        id: "evt-long",
                        title: "很长的跨日事件标题用于检查网格裁切",
                        startsAt: "2026-12-02T15:00:00Z",
                        endsAt: "2026-12-04T03:00:00Z",
                    },
                ],
                { withWorkspace: true },
            );
            await openCalendar(page, { withWorkspace: true });

            await switchLayout(page, "week");
            await expectNoHorizontalOverflow(page, "html");
            await expectNoHorizontalOverflow(page, '[data-testid="calendar-week-grid"]');
            await expectNoHorizontalOverflow(page, '[data-testid="calendar-week-view"]');
            await expectNoHorizontalOverflow(page, '[data-testid="calendar-page"]');

            await switchLayout(page, "month");
            await expectNoHorizontalOverflow(page, '[data-testid="calendar-month-grid"]');
            await expectNoHorizontalOverflow(page, '[data-testid="calendar-month-view"]');
        });
    });
}
