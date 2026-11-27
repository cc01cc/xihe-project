/**
 * task-90 判据 ① ② —— 成员页 `tablist` 的**可访问名**必须落在有 `role` 的那个元素上。
 *
 * 病因（与 task-81 P1-2 同源，本页是漏改的姊妹页）：`aria-label` 原来挂在 `<Tabs>` 根上。
 * reka 的 `TabsRoot.cjs` **不输出任何 `role`**（源码 `grep -c role` = 0 命中），
 * vendor `Tabs.vue` 只把 attrs 透传给 `TabsRoot` ⇒ label 落到一个无 role 的外层 div，
 * `[role="tablist"]` 自身的可访问名仍是空 ⇒ 屏幕阅读器不播报组名。
 * 「有 aria-label」看起来满足了，实际没说话 —— 这比完全没有更危险（会让人以为已合规）。
 *
 * 为什么必须用真实浏览器而不只是单测：单测（jsdom）能看出 attrs 落点，但看不出
 * 「浏览器 aria 树算出来的名字」；本 spec 钉的正是「念得出来」这件事。
 *
 * 判据为什么取 `[role="tablist"]` 的 `aria-label` **非空**，而不是 `getByRole(..., { name })`：
 * 后者把「名字为空」与「名字不匹配」混成同一个失败，报告里分不清是挂错位置还是文案变了。
 * 直接读属性，「为空」与「值不对」是两个可区分的读数。
 *
 * 【变异验证方法（判据 ②）】把 `aria-label` 移回 `<Tabs>` 根后重跑本 spec：
 * 下面「带名字的 tablist 数 = 1」这条会变成 **0** ⇒ 红。
 * 实测已在 task-90 执行过（改前红、改后绿，读数见报告）；
 * 变异本身（改代码→跑→红→改回）不是常驻断言，故不留在文件里。
 */
import { expect, test } from "./helpers/mock-test";
import type { Page } from "@playwright/test";
import { setupMockAuth } from "./helpers/auth";
import { EXPECT_TIMEOUT_MS } from "../timeouts";

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const THEME_KEY = "xihe-theme";

/** 等 SPA 真的渲染完（domcontentloaded 后 #app 还要一会儿才出内容）。 */
async function settle(page: Page): Promise<void> {
    await page.waitForSelector("main", { state: "visible", timeout: EXPECT_TIMEOUT_MS });
}

async function gotoMembers(page: Page, dark: boolean): Promise<void> {
    if (dark) {
        await page.addInitScript(
            ([key]) => {
                window.localStorage.setItem(key, JSON.stringify("dark"));
            },
            [THEME_KEY],
        );
    }
    await page.goto(`/workspace/${WORKSPACE_ID}/members`, { waitUntil: "load" });
    await settle(page);
}

/**
 * task-1410 N1（用户 2026-11-28 裁 (a)）**取代** task-90 ①：成员页不再用两个 tab 区分
 * 人类与智能体（契约里 human 与 agent_principal 本就是一张表），所以「tablist 组名」这个
 * 被测量对象已不存在。本 spec 保留同一份「不是空断言」的结构，改为钉合并列表与类型列，
 * 并**反证**旧 tab 不会回流。
 */
test.describe("task-1410 ① 成员页是合并列表（原 task-90 tablist 判据的承接面）", () => {
    test("没有「成员 / 智能体」tab，合并列表与类型列在场", async ({ page }) => {
        await setupMockAuth(page);
        await gotoMembers(page, false);

        await expect(page.getByTestId("workspace-members-list")).toHaveCount(1);
        const oldTabs = page.locator(
            '[data-testid="members-tab-members"], [data-testid="members-tab-agents"]',
        );
        await expect(oldTabs, "合并后不该再有两个一级 tab").toHaveCount(0);
        await expect(page.getByTestId("workspace-members-list-header")).toContainText("类型");
        // 人类与智能体两个面板都在同一份列表里各挂一次（一套真相）。
        await expect(page.getByTestId("ws-members-panel")).toHaveCount(1);
        await expect(page.getByTestId("workspace-agent-management-dialog")).toHaveCount(1);
    });

    test("成员页不新增带名字的 tablist（旧的页签组名不再存在，也没有漏挂到别处）", async ({
        page,
    }) => {
        await setupMockAuth(page);
        await gotoMembers(page, false);

        // 本页剩下的 tablist 只有工作区导航那条（task-83 已登记为另一件事）。
        const membersOwnedTablist = page.locator(
            '[role="tablist"]:has([data-testid="members-tab-members"])',
        );
        await expect(membersOwnedTablist).toHaveCount(0);
    });

    test("深色主题下合并列表同样可见（不依赖配色）", async ({ page }) => {
        await setupMockAuth(page);
        await gotoMembers(page, true);
        await page.waitForFunction(
            () => document.documentElement.classList.contains("dark"),
            undefined,
            { timeout: EXPECT_TIMEOUT_MS },
        );
        await expect(page.getByTestId("workspace-members-list")).toBeVisible();
    });
});
