import type { Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { MOCK_DEFAULT_WORKSPACE_ID, setupMockAuth, setupMockSessions } from "./helpers/auth";

/**
 * 首页点击可达性：移动端没有 GlobalRail，因此 picker 的全局索引与移动抽屉必须承担
 * 日历、消息、顶层自动化总览的入口；选中工作区后还必须有一条显式回 picker 的站内路径。
 * 本文件只通过点击到达目标，不把 `page.goto(target)` 当可达性证据。
 */
const SESSION_ID = "33333333-3333-4333-8333-333333333333";

interface ReachableDestination {
    name: string;
    linkTestId: string;
    /** The href rendered on the link; legacy aliases may differ from the canonical landing path. */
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
        linkTestId: "workspace-picker-link-messages",
        path: "/notifications",
        surfaceTestId: "notifications-page",
    },
    {
        name: "automations",
        linkTestId: "workspace-picker-link-scheduled-tasks",
        path: "/scheduled-tasks",
        surfaceTestId: "scheduled-tasks-page",
    },
] as const;

const DRAWER_DESTINATIONS: readonly ReachableDestination[] = [
    {
        name: "calendar",
        linkTestId: "sidebar-global-calendar",
        path: "/calendar",
        surfaceTestId: "calendar-page",
    },
    {
        name: "messages",
        linkTestId: "sidebar-global-messages",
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
        linkTestId: "sidebar-all-workspaces",
        href: "/workspace",
        path: "/workbench",
        surfaceTestId: "workspace-picker",
    },
] as const;

async function installShellStubs(page: Page): Promise<void> {
    await page.route(/\/api\/v1\/calendar\/events(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ events: [] }),
        });
    });
    await page.route(/\/api\/v1\/announcements(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify([]),
        });
    });
    await page.route(/\/api\/v1\/announcements\/subscriptions$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify([]),
        });
    });
    await page.route(
        /\/api\/v1\/workspaces\/[^/]+\/decisions\?screen=unfulfilled$/,
        async (route) => {
            if (route.request().method() !== "GET") return route.fallback();
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ decisions: [] }),
            });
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

test.describe("首页点击可达性", () => {
    test.describe("desktop", () => {
        test.use({ viewport: { width: 1440, height: 900 } });

        test("从 picker 点击到日历、消息、顶层自动化", async ({ page }) => {
            await clickEveryDestinationFromHome(page);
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

        test("工作区根页移动抽屉四项用普通 click 可达", async ({ page }) => {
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
            await installShellStubs(page);

            for (const destination of DRAWER_DESTINATIONS) {
                await page.goto(`/workbench/${MOCK_DEFAULT_WORKSPACE_ID}`, {
                    waitUntil: "domcontentloaded",
                });
                await expect(page.getByTestId("workspace-sessions-index")).toBeVisible({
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
            await page.goto(`/workbench/${MOCK_DEFAULT_WORKSPACE_ID}/session/${SESSION_ID}`, {
                waitUntil: "domcontentloaded",
            });

            await expect(page.getByTestId("mobile-sidebar-toggle")).toBeVisible({
                timeout: 8_000,
            });
            await page.getByTestId("mobile-sidebar-toggle").click();
            const switchWorkspace = page.getByTestId("sidebar-all-workspaces");
            await expect(switchWorkspace).toHaveAttribute("href", "/workspace");
            await switchWorkspace.click();

            await expect(page).toHaveURL((url) => url.pathname === "/workbench", {
                timeout: 8_000,
            });
            await expect(page.getByTestId("workspace-picker")).toBeVisible();
        });
    });
});
