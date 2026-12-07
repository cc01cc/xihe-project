import { type Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { EXPECT_TIMEOUT_MS } from "../timeouts";
import { openDockPanel } from "../helpers/dock";

/**
 * task-504 A 步：**窄档让位以实测行宽为准**（D-1413 同族）。
 *
 * <p>修前读数（真栈 1024）：body 1014 / 导航 297 / 工作台 661 / 树 40 / 主列 **621** ——
 * 主列低于 640 硬底线，而挤压模型用派生值（viewport − rail − nav = 728）算出 688 ⇒ **不让位**。
 * D-1829 后 640 是提示线而非硬底线：导航让尽后两栏仍同行，主列允许破线并记录一次性提示。
 * 本 spec 钉「窄档让位可观测 + 破线有提示 + 两栏不被拆散」，并给 1440 档一条不得变差的对照。</p>
 */

const WORKSPACE_PATH = "/workbench/11111111-1111-4111-8111-111111111111/session/session-1";
const MAIN_MIN_WIDTH = 640;
const GLOBAL_LAYOUT_PATH = "/api/v1/user-layouts/global";

function globalLayoutView(mainFloorHintShown: boolean, revision: number) {
    return {
        scope: "global",
        workspaceId: null,
        navWidth: null,
        treeWidth: null,
        dockWidth: null,
        orgTreeWidth: null,
        sessionOrder: [],
        pinnedPanelViews: [],
        mainFloorHintShown,
        schemaVersion: 1,
        revision,
    };
}

async function settle(page: Page): Promise<void> {
    await page.waitForFunction(
        () => {
            const key = [
                Math.round(
                    document
                        .querySelector('[data-testid="workspace-workbench"]')
                        ?.getBoundingClientRect().width ?? -1,
                ),
                Math.round(
                    document
                        .querySelector('[data-testid="workspace-main"]')
                        ?.getBoundingClientRect().width ?? -1,
                ),
            ].join("/");
            const box = globalThis as { __p504?: { at: number; key: string } };
            const now = performance.now();
            if (!box.__p504 || box.__p504.key !== key) {
                box.__p504 = { at: now, key };
                return false;
            }
            return now - box.__p504.at >= 300;
        },
        undefined,
        { timeout: EXPECT_TIMEOUT_MS, polling: 50 },
    );
}

async function geometry(page: Page) {
    return page.evaluate(() => {
        const w = (sel: string): number => {
            const el = document.querySelector(sel);
            return el ? Math.round(el.getBoundingClientRect().width) : -1;
        };
        const rail = document.querySelector('[data-testid="sidebar"]');
        return {
            innerWidth: window.innerWidth,
            body: Math.round(document.body.getBoundingClientRect().width),
            sidebar: rail ? Math.round(rail.getBoundingClientRect().width) : -1,
            workbench: w('[data-testid="workspace-workbench"]'),
            tree: w('[data-testid="workspace-file-rail"]'),
            main: w('[data-testid="workspace-main"]'),
            dock: w('[data-testid="workspace-aux-panel"]'),
            navCollapsed: document.querySelector('[data-testid="sidebar-panel"]') === null,
        };
    });
}

test.describe("task-504 窄档让位（实测行宽）", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
        // The floor hint is durable now. The shared auth fixture only implements the
        // default GET, so this spec supplies the matching PATCH instead of falling
        // through to the real backend/404.
        let mainFloorHintShown = false;
        let revision = 0;
        await page.route(
            (url) => url.pathname === GLOBAL_LAYOUT_PATH,
            async (route) => {
                const request = route.request();
                if (request.method() === "GET") {
                    await route.fulfill({
                        status: 200,
                        contentType: "application/json",
                        body: JSON.stringify(globalLayoutView(mainFloorHintShown, revision)),
                    });
                    return;
                }
                if (request.method() === "PATCH") {
                    const patch = request.postDataJSON() as {
                        expectedRevision?: number;
                        mainFloorHintShown?: boolean;
                    };
                    if (patch.expectedRevision !== revision) {
                        await route.fulfill({
                            status: 409,
                            contentType: "application/problem+json",
                            body: JSON.stringify({
                                type: "about:blank",
                                title: "Layout revision conflict",
                                status: 409,
                                code: "LAYOUT_REVISION_CONFLICT",
                                currentRevision: revision,
                            }),
                        });
                        return;
                    }
                    if (typeof patch.mainFloorHintShown === "boolean") {
                        mainFloorHintShown = patch.mainFloorHintShown;
                    }
                    revision += 1;
                    await route.fulfill({
                        status: 200,
                        contentType: "application/json",
                        body: JSON.stringify(globalLayoutView(mainFloorHintShown, revision)),
                    });
                    return;
                }
                await route.fallback();
            },
        );
        await setupMockSessions(page, { sessions: [{ id: "session-1", title: "Session 1" }] });
    });

    test("1024 档：右栏保持在场，主列破 640 时落一次性提示", async ({ page }) => {
        await page.setViewportSize({ width: 1024, height: 800 });
        await page.goto(WORKSPACE_PATH);
        await page.waitForSelector('[data-testid="workspace-main"]', {
            state: "attached",
            timeout: EXPECT_TIMEOUT_MS,
        });
        await openDockPanel(page, "files");
        await settle(page);
        const g = await geometry(page);
        console.log("task504 1024 " + JSON.stringify(g));
        expect(g.sidebar, "导航不得消失").toBeGreaterThan(0);
        expect(g.main, "主列仍有实际宽度").toBeGreaterThan(0);
        expect(g.dock, "右栏不得因主列破线而被关掉").toBeGreaterThan(0);
        expect(
            Math.abs(g.main + g.dock - g.workbench),
            "两栏必须继续吃掉工作台整行",
        ).toBeLessThanOrEqual(2);
        if (g.main < MAIN_MIN_WIDTH) {
            await expect(
                page
                    .locator("[data-sonner-toast]")
                    .filter({ hasText: "窗口较窄：主列已压缩到 640px 以下" }),
                "主列低于 640 时必须给一次性提示，而不是静默破线",
            ).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        }
    });

    test("1440 档对照：本卡改动不得让宽档变差", async ({ page }) => {
        await page.setViewportSize({ width: 1440, height: 900 });
        await page.goto(WORKSPACE_PATH);
        await page.waitForSelector('[data-testid="workspace-main"]', {
            state: "attached",
            timeout: EXPECT_TIMEOUT_MS,
        });
        await settle(page);
        const g = await geometry(page);
        console.log("task504 1440 " + JSON.stringify(g));
        expect(g.main).toBeGreaterThanOrEqual(MAIN_MIN_WIDTH);
        // 修前 1440 档主列 797（真栈）/ 树 240；改动只应在「实测不够」时让位
        expect(g.sidebar).toBeGreaterThan(200);
    });
});
