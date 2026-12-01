/**
 * task-369 / D-1978：现行手写双容器契约。
 *
 * dockview 单实例实验已冻结，产品路径只有两个同级容器：
 * - `main`：workbench 作用域的会话/路由页签；
 * - `right`：当前会话作用域的辅助面板。
 *
 * 本 spec 守住三件事：
 * 1. 每个会话只有 main/right 两行，页面不存在 `.dv-dockview`；
 * 2. 页签只能在本会话的 main ↔ right 之间迁移，不跨会话；
 * 3. files 是右栏普通页签，折叠/关闭不复活独立树容器。
 */
import { expect, test } from "./helpers/mock-test";
import type { Page } from "@playwright/test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { EXPECT_TIMEOUT_MS } from "../timeouts";
import { waitForSettledLayout } from "../helpers/frame-gate";

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const SESSIONS = ["task369-a", "task369-b"] as const;

function row(page: Page, container: "main" | "right") {
    return page.locator(`[data-testid="workspace-container-tabs"][data-container="${container}"]`);
}

async function rowTabIds(page: Page, container: "main" | "right"): Promise<string[]> {
    return row(page, container)
        .locator("[data-tab-id]")
        .evaluateAll((nodes) => nodes.map((node) => node.getAttribute("data-tab-id") ?? ""));
}

async function openSession(page: Page, sessionId: string): Promise<void> {
    await page.goto(`/workbench/${WORKSPACE_ID}/session/${sessionId}`);
    await page.locator('[data-testid="workspace-main"]').waitFor({
        state: "visible",
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(page.getByTestId(`workspace-container-tab-main-session:${sessionId}`)).toBeVisible(
        {
            timeout: EXPECT_TIMEOUT_MS,
        },
    );
    await expect(row(page, "main")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await waitForSettledLayout(page, { timeoutMs: 3000 });
}

async function ensureDockOpen(page: Page): Promise<void> {
    const toggle = page.getByTestId("workspace-dock-toggle");
    await expect(toggle, "会话页顶栏必须有右栏开合入口").toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    if ((await toggle.getAttribute("aria-pressed")) !== "true") {
        await toggle.click({ timeout: EXPECT_TIMEOUT_MS });
    }
    await expect(page.getByTestId("workspace-aux-panel")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
}

async function chooseFromBlank(
    page: Page,
    container: "main" | "right",
    view: string,
): Promise<void> {
    if (container === "right") await ensureDockOpen(page);
    await page.getByTestId(`workspace-container-plus-${container}`).click({
        timeout: EXPECT_TIMEOUT_MS,
    });
    const picker = page.getByTestId("dock-panel-picker");
    await expect(picker).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    const tile = page.getByTestId(`dock-panel-picker-tile-${view}`);
    if ((await tile.count()) > 0) {
        await tile.click({ timeout: EXPECT_TIMEOUT_MS });
    } else {
        await page.getByTestId("dock-panel-picker-search").fill(view, {
            timeout: EXPECT_TIMEOUT_MS,
        });
        const option = page.getByTestId(`dock-panel-picker-option-${view}`);
        await expect(option).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await option.click({ timeout: EXPECT_TIMEOUT_MS });
    }
    await expect(picker).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
}

async function ensureFilesPanel(page: Page): Promise<void> {
    const files = page.getByTestId("dock-tab-files");
    if ((await files.count()) === 0) {
        await chooseFromBlank(page, "right", "files");
    } else {
        await files.click({ timeout: EXPECT_TIMEOUT_MS });
    }
    await expect(page.getByTestId("workspace-file-tree")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
}

test.beforeEach(async ({ page }) => {
    await setupMockAuth(page);
    await setupMockSessions(page, {
        sessions: SESSIONS.map((id) => ({ id, title: id })),
    });
    await page.setViewportSize({ width: 1920, height: 1080 });
});

test("每会话只有 main/right 两个手写容器，不存在 dockview 单实例", async ({ page }) => {
    await openSession(page, SESSIONS[0]);

    const rows = page.locator('[data-testid="workspace-container-tabs"]');
    await expect(rows).toHaveCount(2);
    expect(
        await rows.evaluateAll((nodes) => nodes.map((node) => node.getAttribute("data-container"))),
    ).toEqual(["main", "right"]);
    await expect(row(page, "main")).toHaveAttribute("data-scope", "workbench");
    await expect(row(page, "right")).toHaveAttribute("data-scope", "session");
    await expect(page.locator(".dv-dockview")).toHaveCount(0);
    await expect(page.locator(".dv-groupview")).toHaveCount(0);
    await expect(row(page, "main").locator('[role="tab"]')).not.toHaveCount(0);
    await expect(row(page, "right").locator('[role="tab"]')).not.toHaveCount(0);
});

test("页签可在本会话 main ↔ right 迁移：迁移菜单与 DOM 同源", async ({ page }) => {
    await openSession(page, SESSIONS[0]);
    await chooseFromBlank(page, "main", "code");

    const mainCode = page.getByTestId("workspace-container-tab-main-pane:main:code");
    const rightCode = page.getByTestId("dock-tab-pane:right:code");
    await expect(mainCode).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await expect(rightCode).toHaveCount(0);

    await mainCode.click({ button: "right", timeout: EXPECT_TIMEOUT_MS });
    await page.getByTestId("dock-tab-context-transfer").click({ timeout: EXPECT_TIMEOUT_MS });
    await expect(rightCode).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await expect(mainCode).toHaveCount(0);
    expect(await rowTabIds(page, "right")).toContain("pane:right:code");

    await rightCode.click({ button: "right", timeout: EXPECT_TIMEOUT_MS });
    await page.getByTestId("dock-tab-context-transfer").click({ timeout: EXPECT_TIMEOUT_MS });
    await expect(mainCode).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await expect(rightCode).toHaveCount(0);
    expect(await rowTabIds(page, "main")).toContain("pane:main:code");
});

test("右栏页签按会话隔离：A 的 code 与 B 的 members 互不泄漏并各自恢复", async ({ page }) => {
    await openSession(page, SESSIONS[0]);
    await chooseFromBlank(page, "right", "code");
    await expect(page.getByTestId("dock-tab-code")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });

    await openSession(page, SESSIONS[1]);
    await chooseFromBlank(page, "right", "members");
    await expect(page.getByTestId("dock-tab-members")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    expect(await rowTabIds(page, "right")).not.toContain("code");

    await openSession(page, SESSIONS[0]);
    expect(await rowTabIds(page, "right")).toContain("code");
    await expect(page.getByTestId("dock-tab-members")).toHaveCount(0);
});

test("files 是右栏页签：折叠只收面板体，关闭页签才移除树", async ({ page }) => {
    await openSession(page, SESSIONS[0]);
    await ensureFilesPanel(page);

    await page.getByTestId("workspace-toolbar-toggle-tree").click({
        timeout: EXPECT_TIMEOUT_MS,
    });
    const rail = page.getByTestId("workspace-file-rail");
    await expect(rail).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await expect(page.getByTestId("workspace-file-tree")).toHaveCount(0);
    expect(Math.round((await rail.boundingBox())?.width ?? 0)).toBe(40);

    await page.getByTestId("workspace-tree-expand").click({ timeout: EXPECT_TIMEOUT_MS });
    await expect(page.getByTestId("workspace-file-tree")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });

    await page.getByTestId("dock-tab-close-files").click({ timeout: EXPECT_TIMEOUT_MS });
    await expect(page.getByTestId("workspace-file-tree")).toHaveCount(0);
    await expect(rail).toHaveCount(0);
    await expect(row(page, "main")).toBeVisible();
    await expect(page.getByTestId("workspace-aux-panel")).toBeVisible();
});

test("files 面板宽度跟随右栏，而不是复活独立树列", async ({ page }) => {
    await openSession(page, SESSIONS[0]);
    await ensureFilesPanel(page);

    const geometry = await page.evaluate(() => {
        const dock = document.querySelector<HTMLElement>('[data-testid="workspace-aux-panel"]');
        const files = document.querySelector<HTMLElement>('[data-testid="workspace-file-tree"]');
        return {
            dock: dock?.getBoundingClientRect().width ?? -1,
            files: files?.getBoundingClientRect().width ?? -1,
            separateTreeContainers: document.querySelectorAll(
                '[data-testid="workspace-container-tabs"][data-container="tree"]',
            ).length,
        };
    });
    console.log("[task369] dual-container geometry " + JSON.stringify(geometry));
    expect(geometry.dock).toBeGreaterThan(0);
    expect(Math.abs(geometry.files - geometry.dock)).toBeLessThanOrEqual(4);
    expect(geometry.separateTreeContainers).toBe(0);
});
