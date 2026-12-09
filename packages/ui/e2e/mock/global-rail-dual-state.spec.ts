// timeout-exempt: long E2E step(s) reviewed in task-189 (mock lane boot + module menus)
import type { Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { GLOBAL_MODULES } from "../../src/lib/globalModules";

/**
 * task-189 / BL-584 / BL-578 / D-896（**④b 已由 D-899 推翻**，`task-259` 回退）：
 * 全局条双态 + 二级菜单的**真浏览器证据**。
 *
 * <p>为什么必须是 Playwright 而不是 jsdom：本卡要证明的三件事都在「真实布局 + 真实 popup」上——
 * ① 折叠/展开的**实测宽度**（56px ↔ 192/224px，vendor Sidebar 的 `--sidebar-width` 变量参与），
 * ② `DropdownMenu` 的 popup 真的挂在 body 上并可按 `side=right` 定位，
 * ③ 键盘（Tab → Enter/Space）能开菜单与切态。这三条 jsdom 全测不了（reka-ui 的程序化选择
 * 与 popup 定位在 jsdom 下不存在，见 `packages/ui/AGENTS.md` §Reka UI 交互陷阱）。
 * ④（`task-259`）**指针停在模块行上不开菜单** —— 这是一条"什么都没发生"的断言，只有真实
 * 浏览器 + 真墙钟等待才判得了（jsdom 里没有指针合成，删 handler 与没触发同读数）。它与
 * 第 1 条用例里「chevron 点击后菜单出现」**成对**：只留前者会变成"删了菜单也算绿"。</p>
 */

/** 折叠态 56px（vendor `--sidebar-width-icon: 3.5rem`）；断言留 ±8px 容差（边框/内距）。 */
const RAIL_COLLAPSED_MAX = 72;
/** 展开态默认 192px；只断言「明显更宽」而不钉死像素（宽度是持久化状态，不是设计常量）。 */
const RAIL_EXPANDED_MIN = 150;

test.describe("GlobalRail 双态 + 二级菜单", () => {
    test.beforeEach(async ({ page }) => {
        await page.addInitScript(() => {
            localStorage.setItem("xihe-token", "mock-token");
            localStorage.setItem(
                "xihe-user",
                JSON.stringify({
                    id: "u1",
                    email: "admin@xihe.local",
                    capabilities: {
                        isInstanceAdmin: true,
                        isInstanceSuper: true,
                        workspaceAdminOf: ["ws-1"],
                    },
                }),
            );
            localStorage.setItem(
                "xihe-workspace",
                JSON.stringify({ id: "ws-1", name: "Mock Workspace" }),
            );
        });
        // mock 车道没有后端：所有 API 走空对象兜底（本 spec 只验导航，不验页面数据）。
        await page.route("**/api/v1/**", (route) =>
            route.fulfill({ status: 200, contentType: "application/json", body: "{}" }),
        );
        // task-466（D-1322 可达性实测）：本 spec **不加**会话集合桩 —— 3 条执行用例全 passed、探针 0 命中（/settings/instance/model-config 走设置区左栏，不挂工作区会话分组）。
        // 兜底 `200 {}` 因此不会吞掉合法会话调用（没发就没得吞）。若将来路由/布局改动让它开始发，
        // 按 task-461 / BL-318 先例在兜底**之后**补两形态正则桩（非 GET fallback），别改断言或放宽 console 门。
    });

    async function gotoRail(page: Page) {
        await page.goto("/settings/instance/model-config");
        await expect(page.getByTestId("global-rail")).toBeVisible();
    }

    /**
     * task-1443（用户 2026-11-28 裁定）：模块行不再有二级菜单，整行直接导航。
     * 判据从「折叠态不悬浮开菜单」升级为「菜单节点根本不存在 + 一次点击直达」。
     */
    test("折叠态：无二级菜单节点，模块行一次点击直达落地页", async ({ page }) => {
        await gotoRail(page);

        const rail = page.getByTestId("global-rail");
        const collapsedBox = await rail.boundingBox();
        expect(collapsedBox?.width ?? 999).toBeLessThan(RAIL_COLLAPSED_MAX);

        // ① 老二级菜单通道已整段删除：不是「不可见」，而是 DOM 里没有这族节点。
        await expect(page.locator('[data-testid^="global-rail-menu-"]')).toHaveCount(0);
        const row = await page.getByTestId("global-rail-module-resources").boundingBox();
        if (!row) throw new Error("折叠态模块行没有 bounding box（rail 没渲染出来）");
        await page.mouse.move(row.x + row.width / 2, row.y + row.height / 2);
        await expect(page.locator('[data-testid^="global-rail-menu-"]')).toHaveCount(0);

        // ② 整行按钮直接导航，不存在「先开菜单再点子项」的两步路径。
        await page.getByTestId("global-rail-module-resources").click();
        await expect(page).toHaveURL(/\/resources\/credentials/);
        await expect(page.locator('[data-testid^="global-rail-menu-"]')).toHaveCount(0);
    });

    test("可见切换控件：aria-expanded 翻转 + 宽度变化 + 键盘直达模块", async ({ page }) => {
        await gotoRail(page);

        const toggle = page.getByTestId("global-rail-toggle");
        await expect(toggle).toBeVisible();
        await expect(toggle).toHaveAttribute("aria-expanded", "false");
        await expect(toggle).toHaveAttribute("aria-label", "展开全局导航");

        await toggle.click();
        await expect(toggle).toHaveAttribute("aria-expanded", "true");
        // task-2165 / WUI-008：展开态有第二个收起入口时，文字必须点明它收的是全局导航。
        await expect(toggle).toHaveAttribute("aria-label", "收起全局导航");
        await expect(toggle).toContainText("收起全局导航");

        // 宽度是 CSS 过渡出来的（`transition-[width] duration-200`）⇒ 必须轮询到过渡结束，
        // 不能点完就量：实测点完那一帧量到 67.3px（56 → 192 动画的中间值），会假红。
        await expect
            .poll(async () => (await page.getByTestId("global-rail").boundingBox())?.width ?? 0, {
                timeout: 3_000,
            })
            .toBeGreaterThan(RAIL_EXPANDED_MIN);
        // 展开态文字可见（折叠态是 hidden，两者必须是**不同的渲染**，否则「展开了」只是变宽）。
        await expect(page.getByTestId("global-rail-module-workbench")).toContainText("工作台");
        await expect(page.locator('[data-testid^="global-rail-module-"]')).toHaveCount(
            GLOBAL_MODULES.length,
        );
        await expect(page.locator('[data-testid^="global-rail-menu-"]')).toHaveCount(0);

        // 键盘：Space 也能切（原生 button，不需要鼠标）。
        await toggle.focus();
        await page.keyboard.press("Space");
        await expect(toggle).toHaveAttribute("aria-expanded", "false");

        // 折叠态模块按钮仍在可达性树里；Enter 直接导航，不再打开任何二级菜单。
        const settingsModule = page.getByTestId("global-rail-module-settings");
        await settingsModule.focus();
        await page.keyboard.press("Enter");
        await expect(page).toHaveURL(/\/settings(\/|$)/);
        await expect(page.locator('[data-testid^="global-rail-menu-"]')).toHaveCount(0);
    });

    test("持久化：刷新后折叠态与宽度都恢复（xihe-global-rail 键值原文）", async ({ page }) => {
        // 预置一份「展开 + 非默认宽度 224」的状态：只靠默认值无法区分「恢复」与「没动过」。
        // ⚠️ addInitScript 在**每次**导航（含 `page.reload()`）都会跑：写成无条件 setItem 的话，
        // 刷新会把「收起」重放成「展开」，于是测的不是持久化而是脚本 —— 条件写入是这条断言的前提。
        await page.addInitScript(() => {
            if (!localStorage.getItem("xihe-global-rail")) {
                localStorage.setItem(
                    "xihe-global-rail",
                    JSON.stringify({ open: true, width: 224 }),
                );
            }
        });
        await gotoRail(page);

        const toggle = page.getByTestId("global-rail-toggle");
        await expect(toggle).toHaveAttribute("aria-expanded", "true");
        await expect(toggle).toHaveAttribute("aria-label", "收起全局导航");
        await expect
            .poll(async () => (await page.getByTestId("global-rail").boundingBox())?.width ?? 0, {
                timeout: 3_000,
            })
            .toBeGreaterThan(200);

        const stored = await page.evaluate(() => localStorage.getItem("xihe-global-rail"));
        expect(stored).toBe(JSON.stringify({ open: true, width: 224 }));

        // 收起后**宽度仍留在键里**（收起不改宽度、展开回原宽）。
        await toggle.click();
        await expect(toggle).toHaveAttribute("aria-expanded", "false");
        await expect(toggle).toHaveAttribute("aria-label", "展开全局导航");
        const afterCollapse = await page.evaluate(() => localStorage.getItem("xihe-global-rail"));
        expect(JSON.parse(afterCollapse ?? "{}")).toEqual({ open: false, width: 224 });

        await page.reload();
        await expect(page.getByTestId("global-rail-toggle")).toHaveAttribute(
            "aria-expanded",
            "false",
        );
        await page.getByTestId("global-rail-toggle").click();
        await expect(page.getByTestId("global-rail-toggle")).toHaveAttribute(
            "aria-expanded",
            "true",
        );
        await expect
            .poll(async () => (await page.getByTestId("global-rail").boundingBox())?.width ?? 0, {
                timeout: 3_000,
            })
            .toBeGreaterThan(200);
    });

    test("消息入口在 footer：顺序 + /notifications 可进入且 aria-current=page", async ({
        page,
    }) => {
        await gotoRail(page);
        const footer = page.locator('[data-testid="global-rail"] [data-slot="sidebar-footer"]');
        const order = await footer
            .locator("[data-testid]")
            .evaluateAll((nodes) =>
                nodes
                    .map((node) => node.getAttribute("data-testid") ?? "")
                    .filter(
                        (id) =>
                            id.startsWith("global-rail-module-") ||
                            id === "global-rail-logout" ||
                            id === "global-rail-toggle",
                    ),
            );
        expect(order).toEqual([
            "global-rail-module-notifications",
            "global-rail-module-settings",
            "global-rail-logout",
            "global-rail-toggle",
        ]);
        await page.getByTestId("global-rail-module-notifications").click();
        await expect(page).toHaveURL(/\/notifications$/);
        await expect(page.getByTestId("global-rail-module-notifications")).toHaveAttribute(
            "aria-current",
            "page",
        );
        await expect(page.getByTestId("global-rail-module-workbench")).not.toHaveAttribute(
            "aria-current",
            "page",
        );
    });
});
