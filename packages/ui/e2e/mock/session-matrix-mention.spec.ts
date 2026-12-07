// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
/**
 * PLAN-0658 M1：@ typeahead 键盘交互矩阵（mock lane，无栈）。
 *
 * 覆盖清单（T1.2）：
 *  - 输入 `@` 打开统一候选面（`chat-input-trigger-menu`，mention 组）；
 *  - ↑↓ 循环、Enter 选中插入、Tab 选中插入、Esc 关闭且保留草稿；
 *  - 打字过滤（"@member" 只剩匹配项）；
 *  - 停用主体不出现（Agent Retired 在候选里永远缺席）；
 *  - 「发送（TO）」栏多选：选第二个追加第二枚 chip（task-55 / D-1882③ 后
 *    不再有「代发身份」单选取代语义，TO 也不再默认预选 PRIMARY）。
 *
 * 断言口径：UI testid 状态（listbox/option/aria-selected/chip），不碰 wire。
 */
import type { Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { setupMockParticipants } from "./helpers/session-matrix";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";

const SESSION_ID = "test-session";

async function openComposer(page: Page): Promise<void> {
    await page.goto(`/workbench/11111111-1111-4111-8111-111111111111/session/${SESSION_ID}`);
    await expect(page.getByTestId("chat-input"), "composer mounts").toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
}

test.describe("会话矩阵 M1 — @ typeahead 键盘", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title: "Matrix M1" }] });
        await setupMockParticipants(page, SESSION_ID);
    });

    test("输入 @ 打开统一候选面，mention 组渲染参与者", async ({ page }) => {
        await openComposer(page);
        const input = page.getByTestId("chat-input");
        await input.fill("@");
        const menu = page.getByTestId("chat-input-trigger-menu");
        await expect(menu, "mention listbox opens on @").toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        const options = menu.getByRole("option");
        await expect(options.first(), "at least one candidate").toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        expect(await options.count(), "roster yields multiple candidates").toBeGreaterThanOrEqual(
            2,
        );
        await expect(menu.getByText("Owner One"), "roster human visible").toBeVisible();
        await expect(menu.getByText("Agent Alpha"), "roster agent visible").toBeVisible();
        await expect(menu.getByText("Agent Retired"), "disabled agent must not appear").toHaveCount(
            0,
        );
    });

    test("↑↓ 在候选间循环并用 aria-selected 标出当前项", async ({ page }) => {
        await openComposer(page);
        const input = page.getByTestId("chat-input");
        await input.fill("@");
        const menu = page.getByTestId("chat-input-trigger-menu");
        await expect(menu).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        const options = menu.getByRole("option");
        await expect(options.first()).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        const initialSelected = await options.evaluateAll((nodes) =>
            nodes.map((node) => node.getAttribute("aria-selected") === "true"),
        );
        expect(initialSelected.filter(Boolean).length, "exactly one active option").toBe(1);
        await input.press("ArrowDown");
        const afterDown = await options.evaluateAll((nodes) =>
            nodes.map((node) => node.getAttribute("aria-selected") === "true"),
        );
        expect(afterDown.filter(Boolean).length).toBe(1);
        expect(afterDown.indexOf(true), "active index moves down").not.toBe(
            initialSelected.indexOf(true),
        );
        await input.press("ArrowUp");
        const afterUp = await options.evaluateAll((nodes) =>
            nodes.map((node) => node.getAttribute("aria-selected") === "true"),
        );
        expect(afterUp.indexOf(true), "ArrowUp returns to the initial option").toBe(
            initialSelected.indexOf(true),
        );
    });

    test("Enter 选中当前候选：菜单关闭且草稿里出现该名字", async ({ page }) => {
        await openComposer(page);
        const input = page.getByTestId("chat-input");
        await input.fill("@");
        const menu = page.getByTestId("chat-input-trigger-menu");
        await expect(menu).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        // 第一项是 @all；下移到成员组的 Owner One，再走键盘确认。
        await input.press("ArrowDown");
        await input.press("Enter");
        await expect(menu, "menu closes after pick").toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
        await expect(input, "mention token inserted").toHaveValue(/@Owner One\s*/, {
            timeout: ACTION_TIMEOUT_MS,
        });
    });

    test("指针点击候选：菜单关闭且草稿里出现该名字", async ({ page }) => {
        await openComposer(page);
        const input = page.getByTestId("chat-input");
        await input.fill("@");
        const menu = page.getByTestId("chat-input-trigger-menu");
        await expect(menu).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await menu.getByText("Owner One").click();
        await expect(menu, "menu closes after pointer pick").toBeHidden({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(input, "pointer inserts the mention").toHaveValue(/@Owner One\s*/, {
            timeout: ACTION_TIMEOUT_MS,
        });
    });

    test("Tab 同样选中当前候选（与 Enter 共用 selectActiveItem）", async ({ page }) => {
        await openComposer(page);
        const input = page.getByTestId("chat-input");
        await input.fill("@");
        const menu = page.getByTestId("chat-input-trigger-menu");
        await expect(menu).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await input.press("Tab");
        await expect(menu, "Tab closes the menu").toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
        await expect(input, "Tab inserts the mention too").toHaveValue(/@\S+/, {
            timeout: EXPECT_TIMEOUT_MS,
        });
    });

    test("Esc 关闭候选面但保留草稿文本", async ({ page }) => {
        await openComposer(page);
        const input = page.getByTestId("chat-input");
        await input.fill("@");
        await expect(page.getByTestId("chat-input-trigger-menu")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await input.press("Escape");
        await expect(page.getByTestId("chat-input-trigger-menu")).toBeHidden({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(input, "draft survives Esc").toHaveValue("@");
    });

    test("打字过滤：@member 只剩匹配候选（大小写不敏感）", async ({ page }) => {
        await openComposer(page);
        const input = page.getByTestId("chat-input");
        await input.fill("@member");
        const menu = page.getByTestId("chat-input-trigger-menu");
        await expect(menu).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await expect(menu.getByText("Member Two"), "matched candidate").toBeVisible();
        await expect(menu.getByText("Agent Alpha"), "non-matching candidate filtered").toHaveCount(
            0,
        );
        await expect(menu.getByText("Viewer Three"), "non-matching candidate filtered").toHaveCount(
            0,
        );
    });

    test("「发送（TO）」栏多选：选第二个追加第二枚 chip（不叠加、也不取代）", async ({ page }) => {
        await openComposer(page);
        const bar = page.getByTestId("to-targets-bar");
        await expect(bar, "TO bar renders").toBeVisible({ timeout: ACTION_TIMEOUT_MS });
        // task-55 / D-1882③ / D-1930：TO 初始为空，不再默认预选会话 PRIMARY。
        const chips = page.getByTestId("to-targets-chip");
        await expect(chips, "TO starts empty (no PRIMARY preselection)").toHaveCount(0);
        const field = page.getByTestId("to-targets-input");
        await field.fill("Agent Alpha");
        await expect(page.getByTestId("to-targets-menu"), "TO typeahead opens").toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        await field.press("Enter");
        await expect(chips, "first target committed").toHaveCount(1, {
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(chips.first(), "first target is the one just picked").toContainText(
            "Agent Alpha",
        );
        // 再选第二个 → 追加（multi-select），不是取代。
        await field.fill("Agent Beta");
        await expect(page.getByTestId("to-targets-menu"), "second TO typeahead opens").toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        await field.press("Enter");
        await expect(chips, "multi-select appends instead of replacing").toHaveCount(2, {
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(chips.filter({ hasText: "Agent Alpha" })).toHaveCount(1);
        await expect(chips.filter({ hasText: "Agent Beta" })).toHaveCount(1);
    });
});
