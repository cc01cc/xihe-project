import type { Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth } from "./helpers/auth";

/**
 * task-1021：全局导航「点击被吞」的**常驻**回归（task-1012 一次性脚本的固化）。
 *
 * task-1443 后 rail 不再有二级菜单，模块行本身就是导航目标。本 spec 保留三条点击可靠性判据：
 * 一次点击直达、行右缘仍命中整行按钮、同 tick 连点时最后一次目标获胜。
 *
 * <p>为什么必须在真浏览器：modal 的指针屏蔽、popup 命中区、同 tick 的双次点击都是浏览器合成行为，
 * jsdom 下不存在（`packages/ui/AGENTS.md` §Reka UI 交互陷阱）。</p>
 *
 * <p>无头默认：`pnpm test:e2e`（`e2e/mock/**` 全量）或
 * `pnpm test:e2e:nav-click`（本文件）。需要目视时用 `XIHE_E2E_HEADED=1` 前缀 ——
 * 配置里 headed 是显式开关（`e2e/playwright.config.ts`），不是本 spec 自造。</p>
 *
 * 断言同时钉「`global-rail-menu-*` 零节点」，防止旧二级菜单通道被静默加回来。
 */
test.describe("task-1021：全局导航点击可靠性（rail）", () => {
    test.beforeEach(async ({ page }) => {
        // 与 `resources-ia` / `global-rail-dual-state` 同口径：mock 数据集完整挂载，
        // 而不是自己拼一份 `{}` 兜底（缺字段会让页面渲染半截，红点离根因很远）。
        await setupMockAuth(page, { capabilities: { isInstanceAdmin: true } });
    });

    /** 设置 rail 双态后再进页面；状态键与产品同源（`xihe-global-rail = { open, width }`）。 */
    async function openRail(page: Page, path: string, open: boolean) {
        await page.addInitScript(
            (state) => localStorage.setItem("xihe-global-rail", JSON.stringify(state)),
            { open, width: 192 },
        );
        await page.goto(path);
        await expect(page.getByTestId("global-rail")).toBeVisible();
    }

    /** 用原始指针坐标点击 —— 不做 actionability 重试，读数就是"用户真的点了一下"。 */
    async function clickCenter(page: Page, testId: string) {
        const box = await page.getByTestId(testId).boundingBox();
        if (!box) throw new Error(`${testId} 没有 bounding box（rail 没渲染出来）`);
        await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2);
    }

    test("模块行：一次点击就落地，且不存在二级菜单节点", async ({ page }) => {
        await openRail(page, "/resources/credentials", true);

        await expect(page.locator('[data-testid^="global-rail-menu-"]')).toHaveCount(0);
        expect(await page.evaluate(() => getComputedStyle(document.body).pointerEvents)).toBe(
            "auto",
        );
        await clickCenter(page, "global-rail-module-settings");
        await expect(page).toHaveURL(/\/settings(\/|$)/);
        await expect(page.locator('[data-testid^="global-rail-menu-"]')).toHaveCount(0);
    });

    test("展开态点模块行右缘 14px（旧 chevron 区）→ 必须导航，不是只开菜单", async ({ page }) => {
        await openRail(page, "/resources/credentials", true);

        const row = await page.getByTestId("global-rail-module-settings").boundingBox();
        if (!row) throw new Error("settings 行没有 bounding box");
        // 判据是**导航按钮自身**的右缘：行内没有独立 chevron 列，右缘仍属于导航按钮。
        await page.mouse.click(row.x + row.width - 14, row.y + row.height / 2);

        await expect(page).toHaveURL(/\/settings(\/|$)/);
        await expect(page.locator('[data-testid^="global-rail-menu-"]')).toHaveCount(0);
    });

    test("同一 tick 连点两个模块 → 最终 URL = 最后一次点击目标", async ({ page }) => {
        await openRail(page, "/settings/instance/model-config", false);

        // 同一个事件循环里两次 click()：模拟"手快连点"，中间不给任何帧。
        await page.evaluate(() => {
            const resources = document.querySelector<HTMLElement>(
                '[data-testid="global-rail-module-resources"]',
            );
            const scheduled = document.querySelector<HTMLElement>(
                '[data-testid="global-rail-module-scheduled-tasks"]',
            );
            if (!resources || !scheduled) throw new Error("rail 模块按钮缺失");
            resources.click();
            scheduled.click();
        });

        // 目标取 `/scheduled-tasks`：工作台落地会按 tab 工作区上下文展开成 `/workspace/<id>`，
        // 那是守卫语义不是本卡判据；这里只要「最后一次点击的目标赢了」。
        await expect(page).toHaveURL(/\/scheduled-tasks$/);
    });

    test("消息：无工作区上下文时落在 /notifications，不因 409 弹回工作台", async ({ page }) => {
        // 审查账号可以一个工作区都没有；这条用例把那份真实状态显式造出来。
        await page.addInitScript(() => {
            // localStorage 的同名键会被 `migrateLegacyWorkspace()` 迁回 sessionStorage。
            for (const storage of [localStorage, sessionStorage]) {
                storage.removeItem("xihe-workspace");
                storage.removeItem("xihe-last-location");
            }
        });
        await page.route(/\/api\/v1\/workspaces(\?.*)?$/, (route) =>
            route.request().method() === "GET" ? route.fulfill({ json: [] }) : route.fallback(),
        );
        await page.route("**/api/v1/announcements**", (route) => route.fulfill({ json: [] }));
        let approvalCalls = 0;
        await page.route("**/api/v1/approvals/pending", async (route) => {
            approvalCalls += 1;
            await route.fulfill({
                status: 409,
                contentType: "application/problem+json",
                body: JSON.stringify({
                    type: "about:blank",
                    title: "Workspace context required",
                    status: 409,
                    code: "WORKSPACE_CONTEXT_REQUIRED",
                }),
            });
        });

        await openRail(page, "/workbench", true);
        await expect(page).toHaveURL(/\/workbench$/);

        // 以页面首拉公告为就绪信号：审批若被调用，必然与它在同一轮 onMounted 发出。
        const announcements = page.waitForResponse((response) =>
            response.url().includes("/announcements?limit=50"),
        );
        await clickCenter(page, "global-rail-module-notifications");
        await announcements;

        await expect(page).toHaveURL(/\/notifications$/);
        await expect(page.getByTestId("notifications-approvals-unavailable")).toBeVisible();
        expect(approvalCalls).toBe(0);
    });
});
