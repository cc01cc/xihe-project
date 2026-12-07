// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
/**
 * BL-335 · SSE 订阅上限（429）的 UI 提示：**先红**用例。
 *
 * 背景：CP 在 `WorkspaceEventManager` 达到上限时返回
 * `429 WORKSPACE_EVENT_SUBSCRIBERS_LIMIT`（detail: "Workspace event subscriber limit reached"，
 * 指引是"关掉不用的标签页"），`UserChannelSseManager` 对应 `429 USER_CHANNEL_FULL`。
 * UI 侧零处理：`useWorkspaceSSE` 只把 `Error.message` 存进 `connectionError`，code 丢掉，
 * 页面没有任何可见提示 ⇒ 用户只看到"页面不刷新了"。
 *
 * 本 spec 断言（修复前必红）：
 *  1. 工作区事件流 429 `WORKSPACE_EVENT_SUBSCRIBERS_LIMIT` ⇒ 出现
 *     `[data-channel="workspace"]` 的常驻提示，文案点名文件事件未连接；
 *  2. 用户通道 429 `USER_CHANNEL_FULL` ⇒ `data-channel="user"` 的提示点名用户通知未连接；
 *  3. 提示是 `role="status"`（可被读屏播报），且**不是** toast（不做成 4 秒后消失的临时提示）。
 */
import type { Page } from "@playwright/test";
import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { LONG_TIMEOUT_MS } from "../timeouts";

// 这些 429 是本用例**故意**造出来的订阅上限，逐条放行。
test.use({
    mockAllow: [...DEFAULT_MOCK_ALLOW, String.raw`/events$`, String.raw`/user-events`],
});

const SESSION_ID = "bl335-session";

async function openWorkspace(page: Page) {
    // task-100：本 spec 要在**网络层**给这条 URL 回 429（订阅上限），而默认的 in-page 长连接桩
    // 会抢在网络层之前把它盖掉 ⇒ 显式退回网络层桩形态。
    await setupMockAuth(page, { workspaceEvents: "off" });
    await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title: "BL-335" }] });
}

test.describe("BL-335 SSE 订阅上限提示", () => {
    test("工作区事件流 429 WORKSPACE_EVENT_SUBSCRIBERS_LIMIT ⇒ 页面点名文件事件未连接", async ({
        page,
    }) => {
        await openWorkspace(page);
        await page.route("**/api/v1/workspaces/*/events", async (route) => {
            await route.fulfill({
                status: 429,
                contentType: "application/problem+json",
                body: JSON.stringify({
                    type: "https://xihe.dev/problems/too_many_requests",
                    title: "Too Many Requests",
                    status: 429,
                    code: "WORKSPACE_EVENT_SUBSCRIBERS_LIMIT",
                    detail: "Workspace event subscriber limit reached",
                }),
            });
        });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/bl335-session");

        // 1eea98664：横幅按 channel 拆分；工作区通道的文案已改为「文件事件未连接」。
        const notice = page.locator(
            '[data-testid="sse-subscriber-limit-notice"][data-channel="workspace"]',
        );
        await expect(notice).toHaveCount(1);
        await expect(notice).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(notice).toHaveAttribute("role", "status");
        await expect(notice).toContainText("工作区文件事件连接数已达上限");
        await expect(notice).toContainText("文件事件未连接");
        await expect(notice).toContainText("标签页");
        // 不是 toast：sonner 容器里不该出现这条提示
        await expect(
            page.locator("[data-sonner-toast]").filter({ hasText: "文件事件未连接" }),
        ).toHaveCount(0);
    });

    test("用户通道 429 USER_CHANNEL_FULL ⇒ 页面点名用户通知未连接", async ({ page }) => {
        await openWorkspace(page);
        await page.route("**/api/v1/user-events", async (route) => {
            await route.fulfill({
                status: 429,
                contentType: "application/problem+json",
                body: JSON.stringify({
                    type: "https://xihe.dev/problems/too_many_requests",
                    title: "Too Many Requests",
                    status: 429,
                    code: "USER_CHANNEL_FULL",
                    detail: "user channel subscriber limit reached",
                }),
            });
        });

        await page.goto("/workbench/11111111-1111-4111-8111-111111111111/session/bl335-session");

        // workspace 模拟流也可能报 disconnected；按 channel 取用户通知横幅，避免把两条
        // 合法的分通道提示误判成重复渲染。
        const notice = page.locator(
            '[data-testid="sse-subscriber-limit-notice"][data-channel="user"]',
        );
        await expect(notice).toHaveCount(1);
        await expect(notice).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(notice).toContainText("用户通知连接数已达上限");
        await expect(notice).toContainText("用户通知未连接");
        await expect(notice).toContainText("标签页");
    });
});
