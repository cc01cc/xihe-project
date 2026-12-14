// timeout-exempt: long E2E step(s) use LONG_TIMEOUT_MS (default 30 s)
/**
 * 工具与命令过程渲染矩阵（mock lane，无栈）。
 *
 * 覆盖清单（用户新增维度「中间过程显示」）：
 *  - tool call 卡三态：执行中（running）/ 完成（completed）/ 失败（failed）；
 *  - `exec_command` 输出渲染（raw-arguments 的命令、raw-result 的 stdout、超长截断提示）；
 * - **refusal 卡**（`tool-refusal` + `tool-refusal-code`；
 *    判据是 `refusalCode` 而不是 status）；
 *  - 多工具连续调用的**顺序**。
 *
 * 失败态走产品自身规则（useSSE.toolResultStatus）：result 以 `Tool error:` 开头 ⇒ failed。
 * 事件通道：installContextEventStream + pushContextEvent（同 diagnostics.spec）。
 */
import { type Locator, type Page } from "@playwright/test";
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { setupMockParticipants, setupMockProviderBinding } from "./helpers/session-matrix";
import { installContextEventStream, pushContextEvent } from "./helpers/context-events";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";

const SESSION_ID = "test-session";

async function prepare(page: Page, title: string): Promise<void> {
    await setupMockAuth(page);
    await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title }] });
    await setupMockParticipants(page, SESSION_ID);
    await setupMockProviderBinding(page, SESSION_ID);
    await installContextEventStream(page);
    await page.goto(`/workbench/11111111-1111-4111-8111-111111111111/session/${SESSION_ID}`);
    await expect(page.getByTestId("chat-input"), "composer mounts").toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
    await page.getByTestId("chat-input").fill("跑个命令");
    await page.getByTestId("chat-send-button").click();
    await expect(page.getByText("跑个命令"), "user bubble rendered").toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
}

/**
 * 确保工具卡展开——**不能无条件 click**。
 *
 * `ToolCallCard.vue:165-171` 的 `mustExpand`（refusal / failed / pending / error / waitingOn / job）
 * 会在挂载时把卡片**默认展开**；再点一次折叠行反而把它收起来，随后找 `raw-result` / `tool-refusal`
 * 必然超时（实测失败工具与 refusal 两条）。所以只在 `aria-expanded !== "true"` 时点，点完再钉住状态。
 */
async function ensureToolCardExpanded(card: Locator): Promise<void> {
    if ((await card.getAttribute("aria-expanded")) !== "true") await card.click();
    await expect(card, "tool card expanded").toHaveAttribute("aria-expanded", "true", {
        timeout: ACTION_TIMEOUT_MS,
    });
}

test.describe("会话矩阵 M8 — 工具与命令过程", () => {
    test("exec_command 卡：执行中→完成，参数与 stdout 可展开查看", async ({ page }) => {
        await prepare(page, "Matrix M8 exec");
        await pushContextEvent(page, "tool_call", {
            tool: "execute_command",
            toolCallId: "tc-1",
            arguments: { command: "dir" },
        });
        const card = page.getByTestId("tool-card-toggle").first();
        await expect(card, "tool card renders").toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(card, "tool name on the header").toContainText("execute_command");
        await expect(card, "running status label").toContainText("执行中");
        await pushContextEvent(page, "tool_result", {
            toolCallId: "tc-1",
            result: "file1.txt\nfile2.txt",
        });
        await expect(card, "completed status label").toContainText("已完成", {
            timeout: EXPECT_TIMEOUT_MS,
        });
        await ensureToolCardExpanded(card);
        await expect(
            page.getByTestId("raw-arguments").first(),
            "command args rendered",
        ).toContainText("dir", { timeout: ACTION_TIMEOUT_MS });
        await expect(page.getByTestId("raw-result").first(), "stdout rendered").toContainText(
            "file1.txt",
        );
    });

    test("失败工具：result 以 Tool error 开头 ⇒ 状态为「执行失败」", async ({ page }) => {
        await prepare(page, "Matrix M8 failed");
        await pushContextEvent(page, "tool_call", {
            tool: "exec_command",
            toolCallId: "tc-fail",
            arguments: { command: "exit 1" },
        });
        await pushContextEvent(page, "tool_result", {
            toolCallId: "tc-fail",
            result: "Tool error: command exited with code 1",
        });
        const card = page.getByTestId("tool-card-toggle").first();
        await expect(card, "failed status label").toContainText("执行失败", {
            timeout: LONG_TIMEOUT_MS,
        });
        await ensureToolCardExpanded(card);
        await expect(page.getByTestId("raw-result").first()).toContainText("Tool error", {
            timeout: ACTION_TIMEOUT_MS,
        });
    });

    test("refusal 卡：refusalCode 呈现错误码（不是执行失败）", async ({ page }) => {
        await prepare(page, "Matrix M8 refusal");
        await pushContextEvent(page, "tool_call", {
            tool: "write_file",
            toolCallId: "tc-refused",
            arguments: { path: "a.md" },
        });
        await pushContextEvent(page, "tool_result", {
            toolCallId: "tc-refused",
            result: "",
            refusalCode: "TOOL_GRANT_DENIED",
        });
        const card = page.getByTestId("tool-card-toggle").first();
        await expect(card, "refusal card renders").toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await ensureToolCardExpanded(card);
        await expect(page.getByTestId("tool-refusal"), "refusal block visible").toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        // `TOOL_GRANT_DENIED` 有专门的恢复引导（`ToolCallCard.vue:117` 的 `grantRecovery`）：
        // 卡片渲染 `ErrorRecoveryNotice`（testid `tool-refusal-recovery`）而不是旧的平铺码块，
        // 错误码按「诊断面」约定收在**默认折叠**的技术详情里（同 `ToolCallCard.spec.ts:683-696`）。
        // 所以判据是「展开技术详情后码可读」——不是把码放宽成任意文本。
        const recovery = page.getByTestId("tool-refusal-recovery");
        await expect(recovery, "grant-denied recovery notice visible").toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
        await expect(recovery, "raw code stays folded by default").not.toContainText(
            "TOOL_GRANT_DENIED",
        );
        await page.getByTestId("tool-refusal-recovery-detail-toggle").click();
        await expect(
            page.getByTestId("tool-refusal-recovery-code"),
            "refusal code rendered once the technical detail is expanded",
        ).toHaveText("TOOL_GRANT_DENIED");
    });

    test("超长输出：raw-result 保留开头并显示截断提示", async ({ page }) => {
        await prepare(page, "Matrix M8 truncation");
        const longOutput = `BEGIN-OF-LONG-OUTPUT\n${"x".repeat(2600)}`;
        await pushContextEvent(page, "tool_call", {
            tool: "exec_command",
            toolCallId: "tc-long",
            arguments: { command: "cat big.log" },
        });
        await pushContextEvent(page, "tool_result", { toolCallId: "tc-long", result: longOutput });
        const card = page.getByTestId("tool-card-toggle").first();
        await expect(card, "card renders").toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await ensureToolCardExpanded(card);
        await expect(page.getByTestId("raw-result").first()).toContainText("BEGIN-OF-LONG-OUTPUT", {
            timeout: ACTION_TIMEOUT_MS,
        });
        // 截断提示只保留固定文案（不拼字符总数），并跟随 locale。
        await expect(page.getByText(/输出已截断|Output truncated/)).toBeVisible({
            timeout: ACTION_TIMEOUT_MS,
        });
    });

    test("多工具连续调用：两张卡按调用顺序排列", async ({ page }) => {
        await prepare(page, "Matrix M8 sequence");
        await pushContextEvent(page, "tool_call", {
            tool: "read_file",
            toolCallId: "tc-a",
            arguments: { path: "README.md" },
        });
        await pushContextEvent(page, "tool_result", { toolCallId: "tc-a", result: "# readme" });
        await pushContextEvent(page, "tool_call", {
            tool: "exec_command",
            toolCallId: "tc-b",
            arguments: { command: "dir" },
        });
        await pushContextEvent(page, "tool_result", { toolCallId: "tc-b", result: "a.txt" });
        const cards = page.getByTestId("tool-card-toggle");
        await expect(cards, "two tool cards").toHaveCount(2, { timeout: LONG_TIMEOUT_MS });
        await expect(cards.nth(0), "first call first").toContainText("read_file");
        await expect(cards.nth(1), "second call second").toContainText("exec_command");
    });
});

// ── M1 @ typeahead ─────────────────────────────────────────────────────
// 覆盖：@ 候选面、↑↓/Enter/Tab/Esc、过滤、停用主体缺席、TO 多选。

async function openMentionComposer(page: Page): Promise<void> {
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
        await openMentionComposer(page);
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
        await openMentionComposer(page);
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
        await openMentionComposer(page);
        const input = page.getByTestId("chat-input");
        await input.fill("@");
        const menu = page.getByTestId("chat-input-trigger-menu");
        await expect(menu).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
        await input.press("ArrowDown");
        await input.press("Enter");
        await expect(menu, "menu closes after pick").toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
        await expect(input, "mention token inserted").toHaveValue(/@Owner One\s*/, {
            timeout: ACTION_TIMEOUT_MS,
        });
    });

    test("指针点击候选：菜单关闭且草稿里出现该名字", async ({ page }) => {
        await openMentionComposer(page);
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
        await openMentionComposer(page);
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
        await openMentionComposer(page);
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
        await openMentionComposer(page);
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
        await openMentionComposer(page);
        const bar = page.getByTestId("to-targets-bar");
        await expect(bar, "TO bar renders").toBeVisible({ timeout: ACTION_TIMEOUT_MS });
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
