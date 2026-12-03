// timeout-exempt: mock lane boot + workspace switch re-reads two workspace projections
/**
 * task-1753：工作台（全局模块）→ 当前工作区 → 页面 的**三层**必须在屏幕上读得出来。
 *
 * <p>本 spec 只钉四条，且每条都能被「改回同名 / 面包屑丢名字 / 导航溢出」判红：</p>
 * <ol>
 *   <li>全局 rail 的「工作台」是唯一上层入口，工作区页签里根本没有「工作台」项；</li>
 *   <li>面包屑三段是「工作台 › 当前工作区名 › 页面」，不是「工作区 › 工作区名」；</li>
 *   <li>切到另一个工作区后，面包屑第二段同步成新名字（不残留旧区名）；</li>
 *   <li>1440 / 1920 下导航行不横向溢出（`scrollWidth ≤ clientWidth + 1`）。</li>
 * </ol>
 *
 * <p><b>为什么会话页只测「无二级导航带」</b>：导航带与面包屑是两个读数，不能合并成一条。
 * 本 spec 只用会话页证明第二层（工作区名）仍在、第三层导航带退场；会话页顶栏几何仍由
 * `workspace-chat-chrome.spec.ts`（task-118）守着。</p>
 */
import type { Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import type { MockWorkspaceListRecord } from "./helpers/grouped-sessions";
import { workspaceWire } from "./helpers/workspace-fixture";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS } from "../timeouts";
import { shortId } from "../../src/lib/shortId";

const WS_A = "11111111-1111-4111-8111-111111111111";
const WS_B = "22222222-2222-4222-8222-222222222222";
const WS_A_NAME = "Alpha 工作区";
const WS_B_NAME = "Beta 工作区";

async function stubWorkspaceDetail(page: Page, id: string, name: string): Promise<void> {
    await page.route(`**/api/v1/workspaces/${id}`, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ workspace: workspaceWire({ id, name }) }),
        });
    });
}

async function bootstrap(
    page: Page,
    workspaces: MockWorkspaceListRecord[],
    sessions: Array<{ id: string; title: string; workspaceId: string }>,
): Promise<void> {
    await setupMockAuth(page, {
        workspace: { id: WS_A, name: WS_A_NAME },
        workspaceList: workspaces as unknown as Array<Record<string, unknown>>,
    });
    await setupMockSessions(page, { sessions });
    await stubWorkspaceDetail(page, WS_A, WS_A_NAME);
    await stubWorkspaceDetail(page, WS_B, WS_B_NAME);
}

function navBand(page: Page) {
    return page.getByTestId("workspace-secondary-nav");
}

async function expectBreadcrumb(
    page: Page,
    moduleLabel: string,
    workspaceName: string,
    pageLabel: string,
): Promise<void> {
    const root = page.getByTestId("workspace-breadcrumb");
    await expect(root).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    const items = root.locator('[data-slot="breadcrumb-item"]');
    await expect(items).toHaveCount(3);
    await expect(items.nth(0)).toContainText(moduleLabel);
    await expect(page.getByTestId("workspace-breadcrumb-container")).toHaveText(workspaceName);
    await expect(items.nth(2)).toContainText(pageLabel);
}

for (const width of [1440, 1920]) {
    test(`task-1753：${width} 下全局「工作台」与容器内页签不同义，面包屑含工作区名`, async ({
        page,
    }) => {
        await page.setViewportSize({ width, height: 960 });
        await bootstrap(
            page,
            [
                { id: WS_A, name: WS_A_NAME },
                { id: WS_B, name: WS_B_NAME },
            ],
            [{ id: "s-a1", title: "Alpha 会话", workspaceId: WS_A }],
        );

        await page.goto(`/workbench/${WS_A}`);
        await expect(navBand(page)).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });

        // ① 工作台只存在于全局 rail；进入工作区后只有工作区能力页签。
        const toggle = page.getByTestId("global-rail-toggle");
        if ((await toggle.getAttribute("aria-expanded")) === "false") {
            await toggle.click();
        }
        const globalWorkbench = page.getByTestId("global-rail-module-workbench");
        await expect(globalWorkbench).toContainText("工作台");
        await expect(page.getByTestId("workspace-nav-workbench")).toHaveCount(0);
        const tabs = navBand(page).getByRole("tab");
        await expect(tabs).toHaveCount(9);
        await expect(tabs).toHaveText([
            "概览",
            "任务",
            "决策",
            "成员",
            "个人记事本",
            "资源",
            "自动化任务",
            "环境",
            "设置",
        ]);
        await expect(navBand(page).getByRole("tab", { name: "工作台" })).toHaveCount(0);

        // ② 面包屑三段：工作台 › Alpha 工作区 › 会话索引。
        await expectBreadcrumb(page, "工作台", WS_A_NAME, "会话索引");

        // ③ 容器内导航行不溢出（1440 / 1920 两档都要过）。
        const overflow = await navBand(page).evaluate((el) => ({
            scrollWidth: el.scrollWidth,
            clientWidth: el.clientWidth,
        }));
        expect(
            overflow.scrollWidth,
            `${width} 下导航行不得横向溢出：${JSON.stringify(overflow)}`,
        ).toBeLessThanOrEqual(overflow.clientWidth + 1);
    });
}

test("task-1753：切换工作区后面包屑第二段同步成新区名", async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 960 });
    await bootstrap(
        page,
        [
            { id: WS_A, name: WS_A_NAME },
            { id: WS_B, name: WS_B_NAME },
        ],
        [{ id: "s-a1", title: "Alpha 会话", workspaceId: WS_A }],
    );

    await page.goto(`/workbench/${WS_A}`);
    await expectBreadcrumb(page, "工作台", WS_A_NAME, "会话索引");

    const sidebar = page.getByTestId("sidebar");
    const groupB = sidebar.getByTestId(`sidebar-workspace-group-${WS_B}`);
    await expect(groupB).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await groupB.getByTestId(`sidebar-workspace-group-toggle-${WS_B}`).click({
        timeout: ACTION_TIMEOUT_MS,
    });

    // 工作区 B 没有会话，组内给「在此新建」入口；点它会把 tab 上下文切到 B 并落到 B 的工作台。
    await groupB.getByTestId(`sidebar-workspace-group-new-${WS_B}`).click({
        timeout: ACTION_TIMEOUT_MS,
    });
    await expect(page).toHaveURL(new RegExp(`/workbench/${WS_B}(?:[/?]|$)`), {
        timeout: EXPECT_TIMEOUT_MS,
    });

    await expect(page.getByTestId("workspace-breadcrumb-container")).toHaveText(WS_B_NAME, {
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expectBreadcrumb(page, "工作台", WS_B_NAME, "会话索引");
    await page.getByRole("dialog").getByRole("button", { name: "取消" }).click();
    await page.getByTestId("workspace-nav-overview").click();
    await expectBreadcrumb(page, "工作台", WS_B_NAME, "概览");
    await expect(page.getByTestId("workspace-overview-title")).toHaveText(WS_B_NAME);
    await expect(page.getByTestId("workspace-nav-overview")).toHaveAttribute(
        "aria-selected",
        "true",
    );
});

test("task-1753：缺少工作区名称时区头与面包屑均显示短标识", async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 960 });
    await setupMockAuth(page, {
        workspace: { id: WS_A, name: "" },
        workspaceList: [{ id: WS_A, name: "" }] as unknown as Array<Record<string, unknown>>,
    });
    await setupMockSessions(page, { sessions: [] });
    await stubWorkspaceDetail(page, WS_A, "");

    await page.goto(`/workbench/${WS_A}/overview`);
    await expectBreadcrumb(page, "工作台", shortId(WS_A), "概览");
    await expect(page.getByTestId("workspace-overview-title")).toHaveText(shortId(WS_A));
});

test("task-1786：工作区根页只显示会话索引，点击条目才进入会话正文", async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 960 });
    await bootstrap(
        page,
        [
            { id: WS_A, name: WS_A_NAME },
            { id: WS_B, name: WS_B_NAME },
        ],
        [{ id: "s-a1", title: "Alpha 会话", workspaceId: WS_A }],
    );

    await page.goto(`/workbench/${WS_A}`);
    await expect(page.getByTestId("workspace-sessions-index")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(page.getByTestId("workspace-conversation")).toHaveCount(0);

    const sessionItem = page.getByTestId("sessions-index-item-s-a1");
    await expect(sessionItem).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await sessionItem.click({ timeout: ACTION_TIMEOUT_MS });
    await expect(page).toHaveURL(new RegExp(`/workbench/${WS_A}/session/s-a1(?:[/?]|$)`), {
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(page.getByTestId("workspace-sessions-index")).toHaveCount(0);
    await expect(page.getByTestId("workspace-conversation")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
});

test("task-1753：会话页保留工作区名面包屑，但不挂工作区二级导航带", async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 960 });
    await bootstrap(
        page,
        [
            { id: WS_A, name: WS_A_NAME },
            { id: WS_B, name: WS_B_NAME },
        ],
        [{ id: "s-a1", title: "Alpha 会话", workspaceId: WS_A }],
    );

    await page.goto(`/workbench/${WS_A}/session/s-a1`);
    await expect(page.getByTestId("workspace-breadcrumb")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(page.getByTestId("workspace-secondary-nav")).toHaveCount(0);
    await expect(page.getByTestId("workspace-breadcrumb-container")).toHaveText(WS_A_NAME);
});

test("task-1753：从工作区点击全局「工作台」回到 picker，不弹回原工作区", async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 960 });
    await bootstrap(
        page,
        [
            { id: WS_A, name: WS_A_NAME },
            { id: WS_B, name: WS_B_NAME },
        ],
        [{ id: "s-a1", title: "Alpha 会话", workspaceId: WS_A }],
    );

    await page.goto(`/workbench/${WS_A}/session/s-a1`);
    await expect(page.getByTestId("workspace-conversation")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });

    const toggle = page.getByTestId("global-rail-toggle");
    if ((await toggle.getAttribute("aria-expanded")) === "false") {
        await toggle.click({ timeout: ACTION_TIMEOUT_MS });
    }
    await page.getByTestId("global-rail-module-workbench").click({
        timeout: ACTION_TIMEOUT_MS,
    });

    await expect(page).toHaveURL((url) => url.pathname === "/workbench", {
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(page.getByTestId("workspace-picker")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(page.getByTestId("workspace-secondary-nav")).toHaveCount(0);
});

test("task-1753：面包屑工作区段从具体会话返回会话索引", async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 960 });
    await bootstrap(
        page,
        [
            { id: WS_A, name: WS_A_NAME },
            { id: WS_B, name: WS_B_NAME },
        ],
        [{ id: "s-a1", title: "Alpha 会话", workspaceId: WS_A }],
    );

    await page.goto(`/workbench/${WS_A}`);
    await page.getByTestId("sessions-index-item-s-a1").click({ timeout: ACTION_TIMEOUT_MS });
    await expect(page).toHaveURL(new RegExp(`/workbench/${WS_A}/session/s-a1(?:[/?]|$)`), {
        timeout: EXPECT_TIMEOUT_MS,
    });

    const workspaceCrumb = page.getByTestId("workspace-breadcrumb-container");
    await expect(workspaceCrumb).toHaveAttribute("href", `/workbench/${WS_A}`);
    await workspaceCrumb.click({ timeout: ACTION_TIMEOUT_MS });

    await expect(page).toHaveURL(new RegExp(`/workbench/${WS_A}(?:[/?]|$)`), {
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(page.getByTestId("workspace-sessions-index")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(page.getByTestId("workspace-conversation")).toHaveCount(0);
});

test("task-1753：移动端只读成员可从具体会话返回工作区会话索引", async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await setupMockAuth(page, {
        workspace: { id: WS_A, name: WS_A_NAME },
        workspaceList: [{ id: WS_A, name: WS_A_NAME, workspaceRole: "VIEWER" }],
        workspaceRole: "WS_VIEWER",
        workspaceAdmin: false,
    });
    await setupMockSessions(page, {
        sessions: [{ id: "s-a1", title: "Alpha 会话", workspaceId: WS_A }],
    });
    await stubWorkspaceDetail(page, WS_A, WS_A_NAME);

    await page.goto(`/workbench/${WS_A}/session/s-a1`);
    await expect(page.getByTestId("workspace-secondary-nav")).toHaveCount(0);
    const back = page.getByTestId("session-back-to-workspace");
    await expect(back).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await expect(back).toHaveAttribute("href", `/workbench/${WS_A}`);
    await back.click({ timeout: ACTION_TIMEOUT_MS });

    await expect(page).toHaveURL(new RegExp(`/workbench/${WS_A}(?:[/?]|$)`), {
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(page.getByTestId("workspace-sessions-index")).toBeVisible({
        timeout: EXPECT_TIMEOUT_MS,
    });
    await expect(page.getByTestId("workspace-conversation")).toHaveCount(0);
});
