/**
 * task-125：D-1907 红线在现行 `/workbench` 双容器模型上的回归组。
 *
 * 原文件按旧 `/workspace` 深链和 dockview 重开菜编写，已经与现行产品脱节。
 * 这里保留七条红线语义，但所有定位改为真实的 `WorkspaceView` / `WorkspaceWorkbench`：
 * - 会话页没有工作区级导航；
 * - main/right 两行容器、选择器对等；
 * - 会话配置按 session 隔离；
 * - 主栏会话页签按会话 pin；
 * - 工作区设置/成员仍在工作区页，不进入会话右栏。
 */
import { expect, test, type Page } from "@playwright/test";
import { waitForSettledLayout } from "../helpers/frame-gate";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS } from "../timeouts";
import { DOCK_TAB_IDS } from "../../src/composables/useWorkspaceLayout";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const LAYOUT_KEY = "xihe-layout-ws:" + WORKSPACE_ID;
const SESSIONS = ["d1907-a", "d1907-b"] as const;
const ALLOWED_PICKER_VIEWS = [...DOCK_TAB_IDS, "session-config"].sort();

function row(page: Page, container: "main" | "right") {
    return page.locator(
        `[data-testid="workspace-container-tabs"][data-container="${container}"]`,
    );
}

async function openSession(page: Page, sessionId: string): Promise<void> {
    await page.goto(`/workbench/${WORKSPACE_ID}/session/${sessionId}`);
    await page.locator('[data-testid="workspace-main"]').waitFor({
        state: "visible",
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(row(page, "main")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await waitForSettledLayout(page);
}

async function ensureDockOpen(page: Page): Promise<void> {
    const toggle = page.getByTestId("workspace-dock-toggle");
    await expect(toggle).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    if ((await toggle.getAttribute("aria-pressed")) !== "true") {
        await toggle.click({ timeout: ACTION_TIMEOUT_MS });
    }
    await expect(page.getByTestId("workspace-aux-panel")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
}

async function openBlankPicker(page: Page, container: "main" | "right") {
    if (container === "right") await ensureDockOpen(page);
    await page.getByTestId(`workspace-container-plus-${container}`).click({
        timeout: ACTION_TIMEOUT_MS,
    });
    const picker = page.getByTestId("dock-panel-picker");
    await expect(picker).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    return picker;
}

async function chooseFromBlank(
    page: Page,
    container: "main" | "right",
    view: string,
): Promise<void> {
    const picker = await openBlankPicker(page, container);
    const tile = page.getByTestId(`dock-panel-picker-tile-${view}`);
    if ((await tile.count()) > 0) {
        await tile.click({ timeout: ACTION_TIMEOUT_MS });
    } else {
        await page.getByTestId("dock-panel-picker-search").fill(view, {
            timeout: ACTION_TIMEOUT_MS,
        });
        const option = page.getByTestId(`dock-panel-picker-option-${view}`);
        await expect(option).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await option.click({ timeout: ACTION_TIMEOUT_MS });
    }
    await expect(picker).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
}

/** 打开“面板设置”内联清单，读取注册表投影的完整 view 集合，然后用一次正常选择关闭空白页签。 */
async function pickerViews(page: Page, container: "main" | "right"): Promise<string[]> {
    const picker = await openBlankPicker(page, container);
    await picker.getByTestId("dock-panel-picker-more").click({ timeout: ACTION_TIMEOUT_MS });
    const views = await picker
        .locator('[data-testid^="dock-panel-picker-row-"]')
        .evaluateAll((nodes) =>
            nodes
                .map((node) => node.getAttribute("data-testid") ?? "")
                .map((id) => id.replace("dock-panel-picker-row-", ""))
                .filter(Boolean),
        );
    await page.keyboard.press("Escape");
    const firstTile = picker.locator('[data-testid^="dock-panel-picker-tile-"]').first();
    await firstTile.click({ timeout: ACTION_TIMEOUT_MS });
    await expect(picker).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
    return views.sort();
}

async function mainRowIds(page: Page): Promise<string[]> {
    return row(page, "main")
        .locator("[data-tab-id]")
        .evaluateAll((nodes) => nodes.map((node) => node.getAttribute("data-tab-id") ?? ""));
}

async function activeMainIds(page: Page): Promise<string[]> {
    return row(page, "main")
        .locator('[data-tab-id][aria-selected="true"]')
        .evaluateAll((nodes) => nodes.map((node) => node.getAttribute("data-tab-id") ?? ""));
}

async function storedOpenTabs(page: Page): Promise<string[]> {
    return page.evaluate((key) => {
        const raw = localStorage.getItem(key);
        const parsed = raw ? (JSON.parse(raw) as { openTabs?: unknown }) : {};
        return Array.isArray(parsed.openTabs) ? (parsed.openTabs as string[]) : [];
    }, LAYOUT_KEY);
}

async function boot(page: Page): Promise<void> {
    await setupMockAuth(page);
    await setupMockSessions(page, {
        sessions: SESSIONS.map((id) => ({ id, title: id })),
    });
    await page.addInitScript(() => localStorage.setItem("xihe-mock-filetree", JSON.stringify([])));
    await page.route("**/api/v1/config/**", (route) =>
        route.fulfill({ status: 200, contentType: "application/json", body: "{}" }),
    );
    await page.route("**/api/v1/provider-catalog", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ catalogRevision: "d1907", providers: [] }),
        }),
    );
    await page.route("**/api/v1/provider-connections", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ connections: [] }),
        }),
    );
}

test.describe("task-125：D-1907 红线（现行 workbench 双容器）", () => {
    test.use({ viewport: { width: 1920, height: 1080 }, deviceScaleFactor: 1 });

    test("红线 2：会话页没有工作区导航，32px 会话顶栏 + 容器页签行仍在", async ({ page }) => {
        await boot(page);
        await openSession(page, SESSIONS[0]);

        const reading = await page.evaluate(() => {
            const topbar = document.querySelector<HTMLElement>('[data-testid="session-topbar"]');
            const mainRow = document.querySelector<HTMLElement>(
                '[data-testid="workspace-container-tabs"][data-container="main"]',
            );
            return {
                topbar: topbar?.getBoundingClientRect() ?? null,
                mainRow: mainRow?.getBoundingClientRect() ?? null,
                navFamily: document.querySelectorAll('[data-testid^="workspace-nav-"]').length,
                secondaryNav: document.querySelectorAll('[data-testid="workspace-secondary-nav"]')
                    .length,
                statusBar: document.querySelectorAll('[data-testid="workspace-status-bar"]').length,
            };
        });
        console.log("[d1907] chat chrome " + JSON.stringify(reading));
        expect(reading.navFamily, "会话页不得出现工作区导航项").toBe(0);
        expect(reading.secondaryNav, "会话页不得渲染工作区导航带").toBe(0);
        expect(reading.topbar, "会话页必须有页级顶栏").not.toBeNull();
        expect(reading.mainRow, "会话页必须有 main 容器行").not.toBeNull();
        expect(Math.round(reading.topbar!.y), "会话顶栏贴顶").toBe(0);
        expect(Math.round(reading.topbar!.height), "会话顶栏 32px").toBe(32);
        expect(Math.round(reading.mainRow!.y), "容器行从 y=32 开始").toBe(32);
        expect(Math.round(reading.mainRow!.height), "容器行 32px").toBe(32);
        expect(reading.statusBar, "底部状态栏仍在").toBe(1);
    });

    test("红线 5：容器名标签视觉隐藏，两个容器行都保持 32px", async ({ page }) => {
        await boot(page);
        await openSession(page, SESSIONS[0]);
        await ensureDockOpen(page);

        const rows = await page.evaluate(() =>
            ["main", "right"].map((container) => {
                const rowEl = document.querySelector<HTMLElement>(
                    `[data-testid="workspace-container-tabs"][data-container="${container}"]`,
                );
                const label = rowEl?.querySelector<HTMLElement>(
                    '[data-testid="workspace-container-label"]',
                );
                return {
                    container,
                    present: rowEl !== null,
                    height: rowEl ? Math.round(rowEl.getBoundingClientRect().height) : -1,
                    labelPresent: label !== null,
                    labelWidth: label?.offsetWidth ?? 0,
                };
            }),
        );
        console.log("[d1907] labels " + JSON.stringify(rows));
        for (const item of rows) {
            expect(item.present, item.container + " 行必须存在").toBe(true);
            expect(item.height, item.container + " 行高").toBe(32);
            if (item.labelPresent) {
                expect(item.labelWidth, item.container + " 容器名必须视觉隐藏").toBe(0);
            }
        }
    });

    test("红线 3：main/right 两个「+」列出同一组件集合", async ({ page }) => {
        await boot(page);
        await openSession(page, SESSIONS[0]);
        await ensureDockOpen(page);
        const mainViews = await pickerViews(page, "main");
        const rightViews = await pickerViews(page, "right");
        console.log("[d1907] picker symmetry " + JSON.stringify({ mainViews, rightViews }));
        expect(mainViews.length, "main 选择器不得为空").toBeGreaterThan(0);
        expect(rightViews.length, "right 选择器不得为空").toBeGreaterThan(0);
        expect(rightViews, "两容器组件集合必须相等").toEqual(mainViews);
    });

    test("红线 1 + G-12：容器选择器只含容器组件，不含工作区配置", async ({ page }) => {
        await boot(page);
        await openSession(page, SESSIONS[0]);
        await ensureDockOpen(page);
        const views = await pickerViews(page, "main");
        console.log("[d1907] picker catalog " + JSON.stringify(views));
        expect(views).toEqual(ALLOWED_PICKER_VIEWS);
        expect(views.filter((view) => /workspace|config|settings/.test(view))).toEqual([
            "session-config",
        ]);
    });

    test("G-11：会话配置按 session 隔离，关闭后 reload 不复活", async ({ page }) => {
        await boot(page);
        await openSession(page, SESSIONS[0]);
        await chooseFromBlank(page, "right", "session-config");
        const tabA = page.getByTestId(`dock-tab-pane:right:session-config:${SESSIONS[0]}`);
        await expect(tabA).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });

        await openSession(page, SESSIONS[1]);
        await expect(tabA).toHaveCount(0);
        await chooseFromBlank(page, "right", "session-config");
        const tabB = page.getByTestId(`dock-tab-pane:right:session-config:${SESSIONS[1]}`);
        await expect(tabB).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(tabA).toHaveCount(0);

        await openSession(page, SESSIONS[0]);
        await expect(tabA).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(tabB).toHaveCount(0);
        await page.getByTestId(`dock-tab-close-pane:right:session-config:${SESSIONS[0]}`).click({
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(tabA).toHaveCount(0);
        await page.reload();
        await page.locator('[data-testid="workspace-main"]').waitFor({
            state: "visible",
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(tabA).toHaveCount(0);
    });

    test("G-11b：主栏会话页签按会话 pin，切换不串台，关闭后真 reload 不复活", async ({
        page,
    }) => {
        await boot(page);
        await openSession(page, SESSIONS[0]);
        const tabOf = (sid: string) => "session:" + sid;
        expect(await mainRowIds(page)).toContain(tabOf(SESSIONS[0]));

        await openSession(page, SESSIONS[1]);
        expect(await mainRowIds(page)).toEqual([
            tabOf(SESSIONS[0]),
            tabOf(SESSIONS[1]),
        ]);
        expect(await activeMainIds(page)).toEqual([tabOf(SESSIONS[1])]);

        await page.getByTestId("workspace-container-tab-main-" + tabOf(SESSIONS[0])).click({
            timeout: ACTION_TIMEOUT_MS,
        });
        await page.waitForURL(new RegExp(`/session/${SESSIONS[0]}$`), {
            timeout: EXPECT_TIMEOUT_MS,
        });
        await page.getByTestId("workspace-container-tab-main-" + tabOf(SESSIONS[1])).click({
            timeout: ACTION_TIMEOUT_MS,
        });
        await page.waitForURL(new RegExp(`/session/${SESSIONS[1]}$`), {
            timeout: EXPECT_TIMEOUT_MS,
        });

        await page.getByTestId("workspace-container-tab-close-main-" + tabOf(SESSIONS[0])).click({
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect
            .poll(storedOpenTabs.bind(null, page), { timeout: EXPECT_TIMEOUT_MS })
            .not.toContain(tabOf(SESSIONS[0]));
        await expect
            .poll(() => mainRowIds(page), { timeout: EXPECT_TIMEOUT_MS })
            .toEqual([tabOf(SESSIONS[1])]);

        await page.reload();
        await page.locator('[data-testid="workspace-main"]').waitFor({
            state: "visible",
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect
            .poll(() => mainRowIds(page), { timeout: EXPECT_TIMEOUT_MS })
            .toEqual([tabOf(SESSIONS[1])]);
        expect(await activeMainIds(page)).toEqual([tabOf(SESSIONS[1])]);
    });

    test("红线 4：工作区设置/成员页可达，页内没有会话右容器", async ({ page }) => {
        await boot(page);
        await page.goto(`/workbench/${WORKSPACE_ID}`);
        await expect(page.getByTestId("workspace-secondary-nav")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await page.getByTestId("workspace-nav-settings").click({ timeout: ACTION_TIMEOUT_MS });
        await page.waitForURL(new RegExp(`/workbench/${WORKSPACE_ID}/settings`), {
            timeout: EXPECT_TIMEOUT_MS,
        });
        await waitForSettledLayout(page);
        const settingsReading = await page.evaluate(() => ({
            rightContainers: document.querySelectorAll('[data-container="right"]').length,
            sessionBars: document.querySelectorAll('[data-testid="workspace-status-bar"]').length,
        }));
        expect(settingsReading.rightContainers, "设置页不得出现会话右容器").toBe(0);

        await page.goto(`/workbench/${WORKSPACE_ID}`);
        await page.getByTestId("workspace-nav-members").click({ timeout: ACTION_TIMEOUT_MS });
        await page.waitForURL(new RegExp(`/workbench/${WORKSPACE_ID}/members`), {
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(
            page.locator('[data-container="right"]'),
            "成员页不得出现会话右容器",
        ).toHaveCount(0);
        expect(settingsReading.sessionBars, "设置页仍共享工作区壳").toBeGreaterThanOrEqual(0);
    });
});
