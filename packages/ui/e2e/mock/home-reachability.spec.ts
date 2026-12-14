import type { Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { MOCK_DEFAULT_WORKSPACE_ID, setupMockAuth, setupMockSessions } from "./helpers/auth";
import { fulfilJson } from "./helpers/route-stubs";
import { installSessionGrantAndAuditStubs } from "./helpers/auth-grant-audit";

/**
 * 首页点击可达性：移动端没有 GlobalRail，因此 picker 的全局索引与移动抽屉必须承担
 * 日历、消息、顶层自动化总览的入口；选中工作区后还必须有一条显式回 picker 的站内路径。
 * 本文件只通过点击到达目标，不把 `page.goto(target)` 当可达性证据。
 */
const SESSION_ID = "33333333-3333-4333-8333-333333333333";

interface ReachableDestination {
    name: string;
    linkTestId: string;
    /**The href rendered on the link; aliases may differ from the canonical landing path. */
    href?: string;
    /** Canonical pathname after router redirects. */
    path: string;
    surfaceTestId: string;
}

const DESTINATIONS: readonly ReachableDestination[] = [
    {
        name: "calendar",
        linkTestId: "workspace-picker-link-calendar",
        path: "/calendar",
        surfaceTestId: "calendar-page",
    },
    {
        name: "messages",
        linkTestId: "workspace-picker-link-notifications",
        path: "/notifications",
        surfaceTestId: "notifications-page",
    },
    {
        name: "automations",
        linkTestId: "workspace-picker-link-scheduled-tasks",
        path: "/scheduled-tasks",
        surfaceTestId: "scheduled-tasks-page",
    },
    {
        name: "members",
        linkTestId: "workspace-picker-link-org-members",
        path: "/members",
        surfaceTestId: "org-members-page",
    },
    {
        name: "resources",
        linkTestId: "workspace-picker-link-resources",
        href: "/resources",
        path: "/resources/credentials",
        surfaceTestId: "resources-header",
    },
    {
        name: "settings",
        linkTestId: "workspace-picker-link-settings",
        href: "/settings",
        path: "/settings/instance/model-config",
        surfaceTestId: "settings-layout",
    },
] as const;

const MOBILE_MODULE_EXIT_DESTINATIONS = DESTINATIONS.filter(
    (destination) =>
        destination.name === "calendar" ||
        destination.name === "notifications" ||
        destination.name === "members" ||
        destination.name === "resources" ||
        destination.name === "automations",
);

const DRAWER_DESTINATIONS: readonly ReachableDestination[] = [
    {
        name: "calendar",
        linkTestId: "sidebar-global-calendar",
        path: "/calendar",
        surfaceTestId: "calendar-page",
    },
    {
        name: "messages",
        linkTestId: "sidebar-global-notifications",
        path: "/notifications",
        surfaceTestId: "notifications-page",
    },
    {
        name: "automations",
        linkTestId: "sidebar-global-scheduled-tasks",
        path: "/scheduled-tasks",
        surfaceTestId: "scheduled-tasks-page",
    },
    {
        name: "workspace-picker",
        linkTestId: "sidebar-global-workbench",
        href: "/workspace",
        path: "/workbench",
        surfaceTestId: "workspace-picker",
    },
    {
        name: "members",
        linkTestId: "sidebar-global-org-members",
        path: "/members",
        surfaceTestId: "org-members-page",
    },
    {
        name: "resources",
        linkTestId: "sidebar-global-resources",
        href: "/resources",
        path: "/resources/credentials",
        surfaceTestId: "resources-header",
    },
    {
        name: "settings",
        linkTestId: "sidebar-global-settings",
        href: "/settings",
        path: "/settings/instance/model-config",
        surfaceTestId: "settings-layout",
    },
] as const;

async function installShellStubs(page: Page): Promise<void> {
    await page.route(/\/api\/v1\/calendar\/events(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await fulfilJson(route, { events: [] });
    });
    await page.route(/\/api\/v1\/announcements(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await fulfilJson(route, []);
    });
    await page.route(/\/api\/v1\/announcements\/subscriptions$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await fulfilJson(route, []);
    });
    await page.route(/\/api\/v1\/scheduled-tasks(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await fulfilJson(route, {
            size: 200,
            hasMore: false,
            nextCursor: null,
            tasks: [],
        });
    });
    await page.route(/\/api\/v1\/scratchpad\/notes(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await fulfilJson(route, { notes: [] });
    });
    await page.route(
        /\/api\/v1\/workspaces\/[^/]+\/decisions\?screen=unfulfilled$/,
        async (route) => {
            if (route.request().method() !== "GET") return route.fallback();
            await fulfilJson(route, { decisions: [] });
        },
    );
}

async function openHome(page: Page): Promise<void> {
    await setupMockAuth(page, {
        workspaceEvents: "off",
        workspaceList: [
            { id: MOCK_DEFAULT_WORKSPACE_ID, name: "Reachability", workspaceRole: "OWNER" },
        ],
    });
    await installShellStubs(page);
    await page.addInitScript(() => {
        localStorage.removeItem("xihe-workspace");
        sessionStorage.removeItem("xihe-workspace");
        localStorage.removeItem("xihe-last-location");
    });
    await page.goto("/workspace", { waitUntil: "domcontentloaded" });
    await expect(page.getByTestId("workspace-picker")).toBeVisible();
}

async function clickEveryDestinationFromHome(page: Page): Promise<void> {
    for (const destination of DESTINATIONS) {
        await openHome(page);
        const link = page.getByTestId(destination.linkTestId);
        await expect(link).toHaveAttribute("href", destination.href ?? destination.path);
        await link.click();
        await expect(page).toHaveURL((url) => url.pathname === destination.path, {
            timeout: 8_000,
        });
        await expect(page.getByTestId(destination.surfaceTestId)).toBeVisible({
            timeout: 8_000,
        });
    }
}

async function expectNoHorizontalOverflow(page: Page): Promise<void> {
    const reading = await page.evaluate(() => {
        const root = document.documentElement;
        return {
            scrollWidth: root.scrollWidth,
            clientWidth: root.clientWidth,
        };
    });
    expect(reading.scrollWidth, JSON.stringify(reading)).toBeLessThanOrEqual(
        reading.clientWidth + 1,
    );
}

test.describe("首页点击可达性", () => {
    test.describe("desktop", () => {
        test.use({ viewport: { width: 1440, height: 900 } });

        test("从 picker 点击到日历、消息、顶层自动化", async ({ page }) => {
            await clickEveryDestinationFromHome(page);
        });

        test("desktop keeps the global rail and does not render the mobile exit bar", async ({
            page,
        }) => {
            await openHome(page);
            await page.getByTestId("workspace-picker-link-calendar").click();
            await expect(page.getByTestId("calendar-page")).toBeVisible({ timeout: 8_000 });
            await expect(page.getByTestId("global-rail")).toBeVisible();
            await expect(page.getByTestId("mobile-module-exits")).toBeHidden();
        });

        test("知识库缺口从资源左栏可点击进入解释页", async ({ page }) => {
            await setupMockAuth(page, {
                workspaceEvents: "off",
                workspaceList: [
                    {
                        id: MOCK_DEFAULT_WORKSPACE_ID,
                        name: "Reachability",
                        workspaceRole: "OWNER",
                    },
                ],
            });
            await page.goto("/resources/credentials", { waitUntil: "domcontentloaded" });

            const knowledge = page.getByTestId("settings-nav-resource-knowledge");
            await expect(knowledge).toHaveAttribute("href", "/resources/knowledge");
            await knowledge.click();
            await expect(page).toHaveURL((url) => url.pathname === "/resources/knowledge", {
                timeout: 8_000,
            });
            await expect(page.getByTestId("resources-knowledge-gap")).toBeVisible();
        });
    });

    test.describe("mobile 390px", () => {
        test.use({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2 });

        test("从首页点击到日历、消息、顶层自动化", async ({ page }) => {
            await clickEveryDestinationFromHome(page);
        });

        test("首页全局入口的移动命中区均不小于 44px", async ({ page }) => {
            await openHome(page);
            const boxes = await page
                .getByTestId("workspace-picker-links")
                .locator("a")
                .evaluateAll((links) =>
                    links.map((link) => {
                        const rect = link.getBoundingClientRect();
                        return {
                            id: link.getAttribute("data-testid"),
                            height: rect.height,
                        };
                    }),
                );
            expect(boxes.length).toBeGreaterThanOrEqual(6);
            for (const box of boxes) {
                expect(box.height, String(box.id)).toBeGreaterThanOrEqual(44);
            }
        });

        test("实例级全局模块都有可点击返回出口，且 390px 无横向溢出", async ({ page }) => {
            for (const destination of MOBILE_MODULE_EXIT_DESTINATIONS) {
                await openHome(page);
                await page.getByTestId(destination.linkTestId).click();
                await expect(page.getByTestId(destination.surfaceTestId)).toBeVisible({
                    timeout: 8_000,
                });

                const header = page.getByTestId("mobile-module-exits");
                await expect(header).toBeVisible();
                await expect(page.getByTestId("mobile-module-home")).toHaveAttribute(
                    "href",
                    "/workspace",
                );
                await expect(page.getByTestId("mobile-module-back")).toBeVisible();
                await expect(page.getByTestId("mobile-module-menu")).toBeVisible();
                await expectNoHorizontalOverflow(page);

                await page.getByTestId("mobile-module-home").click();
                await expect(page).toHaveURL((url) => url.pathname === "/workbench", {
                    timeout: 8_000,
                });
                await expect(page.getByTestId("workspace-picker")).toBeVisible({
                    timeout: 8_000,
                });
                await expectNoHorizontalOverflow(page);
            }
        });

        test("工作区移动抽屉在视口内且可被指针命中", async ({ page }) => {
            await setupMockAuth(page, {
                workspaceEvents: "off",
                workspaceList: [
                    {
                        id: MOCK_DEFAULT_WORKSPACE_ID,
                        name: "Reachability",
                        workspaceRole: "OWNER",
                    },
                ],
            });
            await setupMockSessions(page, {
                workspaceId: MOCK_DEFAULT_WORKSPACE_ID,
                sessions: [{ id: SESSION_ID, title: "Reachability session" }],
            });
            // `setupMockSessions` 的 `**/api/v1/sessions/**` 通用桩更晚注册（后注册优先）⇒ 会吃掉
            // `GET /sessions/{id}/grant` 回 404，page-failures 三通道把正文全过的用例判红。
            await installSessionGrantAndAuditStubs(page);
            await page.goto(`/workbench/${MOCK_DEFAULT_WORKSPACE_ID}`, {
                waitUntil: "domcontentloaded",
            });
            await page.getByTestId("mobile-sidebar-toggle").click();

            const drawer = page.getByTestId("sidebar");
            await expect(drawer).toBeVisible();
            const box = await drawer.boundingBox();
            expect(box).not.toBeNull();
            if (!box) return;
            expect(box.x).toBeGreaterThanOrEqual(0);
            expect(box.y).toBeGreaterThanOrEqual(0);
            expect(box.width).toBeGreaterThanOrEqual(240);
            expect(box.x + box.width).toBeLessThanOrEqual(391);
            expect(box.y + box.height).toBeLessThanOrEqual(845);

            const hit = await page.evaluate(
                ({ x, y }) =>
                    Boolean(document.elementFromPoint(x, y)?.closest('[data-testid="sidebar"]')),
                { x: box.x + 24, y: box.y + 56 },
            );
            expect(hit).toBe(true);
        });

        test("键盘可返回、打开全局菜单并跳到另一个全局模块", async ({ page }) => {
            await openHome(page);

            const calendarLink = page.getByTestId("workspace-picker-link-calendar");
            await calendarLink.focus();
            await page.keyboard.press("Enter");
            await expect(page.getByTestId("calendar-page")).toBeVisible({ timeout: 8_000 });

            const back = page.getByTestId("mobile-module-back");
            await back.focus();
            await page.keyboard.press("Enter");
            await expect(page.getByTestId("workspace-picker")).toBeVisible({
                timeout: 8_000,
            });

            const messagesLink = page.getByTestId("workspace-picker-link-notifications");
            await messagesLink.focus();
            await page.keyboard.press("Enter");
            await expect(page.getByTestId("notifications-page")).toBeVisible({ timeout: 8_000 });

            const menu = page.getByTestId("mobile-module-menu");
            await menu.focus();
            await page.keyboard.press("Enter");
            await expect(page.getByTestId("mobile-global-menu")).toBeVisible();

            const membersItem = page.getByTestId("mobile-global-menu-org-members");
            await membersItem.focus();
            await page.keyboard.press("Enter");
            await expect(page.getByTestId("org-members-page")).toBeVisible({ timeout: 8_000 });
            await expectNoHorizontalOverflow(page);
        });

        test("资源页只有一个页面级 h1，移动入口语义指向资源导航", async ({ page }) => {
            await openHome(page);
            await page.getByTestId("workspace-picker-link-resources").click();
            await expect(page.getByTestId("resources-header")).toBeVisible({
                timeout: 8_000,
            });
            await page.getByTestId("resources-drawer-toggle").click();
            await page
                .getByTestId("resources-drawer")
                .getByTestId("settings-nav-resource-credentials")
                .click();
            await expect(page).toHaveURL((url) => url.pathname === "/resources/credentials");
            await expect(page.locator("h1")).toHaveCount(1);
            await expect(page.getByTestId("resources-page-title")).toHaveText("资源");
            await expect(page.getByTestId("resources-drawer-toggle")).toHaveAttribute(
                "aria-label",
                "打开导航: 资源",
            );
        });

        test("工作区根页移动抽屉各全局模块用普通 click 可达", async ({ page }) => {
            await setupMockAuth(page, {
                workspaceEvents: "off",
                workspaceList: [
                    {
                        id: MOCK_DEFAULT_WORKSPACE_ID,
                        name: "Reachability",
                        workspaceRole: "OWNER",
                    },
                ],
            });
            await setupMockSessions(page, {
                workspaceId: MOCK_DEFAULT_WORKSPACE_ID,
                sessions: [{ id: SESSION_ID, title: "Reachability session" }],
            });
            // `setupMockSessions` 的 `**/api/v1/sessions/**` 通用桩更晚注册（后注册优先）⇒ 会吃掉
            // `GET /sessions/{id}/grant` 回 404，page-failures 三通道把正文全过的用例判红。
            await installSessionGrantAndAuditStubs(page);
            await installShellStubs(page);

            for (const destination of DRAWER_DESTINATIONS) {
                await page.goto(`/workbench/${MOCK_DEFAULT_WORKSPACE_ID}`, {
                    waitUntil: "domcontentloaded",
                });
                await expect(page.getByTestId("workspace-overview-page")).toBeVisible({
                    timeout: 8_000,
                });

                await page.getByTestId("mobile-sidebar-toggle").click();
                const layer = page.getByTestId("mobile-sidebar-layer");
                await expect(layer).toBeVisible();
                const link = page.getByTestId(destination.linkTestId);
                await expect(link).toBeVisible();
                await expect(link).toHaveAttribute("href", destination.href ?? destination.path);

                // 普通 click：不使用 force，也不放宽 actionability。
                await link.click();
                await expect(page).toHaveURL((url) => url.pathname === destination.path, {
                    timeout: 8_000,
                });
                await expect(page.getByTestId(destination.surfaceTestId)).toBeVisible({
                    timeout: 8_000,
                });
                // 导航后抽屉必须关闭，不能留下全屏遮罩挡住目标页。
                await expect(page.getByTestId("sidebar")).toBeHidden();
            }
        });

        test("移动抽屉提供返回工作区 picker 的站内入口", async ({ page }) => {
            await setupMockAuth(page, {
                workspaceEvents: "off",
                workspaceList: [
                    {
                        id: MOCK_DEFAULT_WORKSPACE_ID,
                        name: "Reachability",
                        workspaceRole: "OWNER",
                    },
                ],
            });
            await setupMockSessions(page, {
                workspaceId: MOCK_DEFAULT_WORKSPACE_ID,
                sessions: [{ id: SESSION_ID, title: "Reachability session" }],
            });
            // `setupMockSessions` 的 `**/api/v1/sessions/**` 通用桩更晚注册（后注册优先）⇒ 会吃掉
            // `GET /sessions/{id}/grant` 回 404，page-failures 三通道把正文全过的用例判红。
            await installSessionGrantAndAuditStubs(page);
            await page.goto(`/workbench/${MOCK_DEFAULT_WORKSPACE_ID}/session/${SESSION_ID}`, {
                waitUntil: "domcontentloaded",
            });

            await expect(page.getByTestId("mobile-sidebar-toggle")).toBeVisible({
                timeout: 8_000,
            });
            await page.getByTestId("mobile-sidebar-toggle").click();
            const switchWorkspace = page.getByTestId("sidebar-global-workbench");
            await expect(switchWorkspace).toHaveAttribute("href", "/workspace");
            await switchWorkspace.click();

            await expect(page).toHaveURL((url) => url.pathname === "/workbench", {
                timeout: 8_000,
            });
            await expect(page.getByTestId("workspace-picker")).toBeVisible();
        });
    });
});
