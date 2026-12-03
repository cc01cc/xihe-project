import { expect, type Page } from "@playwright/test";
import { LONG_TIMEOUT_MS } from "../../timeouts";

/**
 * Mobile chat has two product surfaces, and tests must follow the product rather than
 * assume the old FAB-only entry:
 *
 * - A routed session renders the inline `ChatPanel` as the primary mobile surface. The
 *   composer is already in the DOM; the FAB is deliberately absent so it cannot cover it.
 * - When a file/directory drill-down owns the mobile body (`hide-chat-panel=false` in
 *   `WorkspaceView`), the bottom sheet is the way back and the FAB is present.
 *
 * This helper keeps the distinction in one place: use the inline composer when it is
 * visible, otherwise recover the chat through the real FAB. It must not reintroduce a FAB
 * on the primary chat surface merely to satisfy old tests.
 */
export async function ensureMobileChat(page: Page, timeoutMs = LONG_TIMEOUT_MS): Promise<void> {
    const composer = page.locator('[data-testid="chat-input"]:visible').first();
    const sheet = page.getByTestId("mobile-chat-sheet");
    const fab = page.getByTestId("mobile-chat-open");

    await expect
        .poll(
            async () => {
                if ((await composer.count()) > 0) return "composer";
                if (await fab.isVisible().catch(() => false)) return "fab";
                return "pending";
            },
            { timeout: timeoutMs, message: "等待移动会话或编辑 drill-down 入口" },
        )
        .not.toBe("pending");

    if ((await composer.count()) > 0) {
        await expect(composer).toBeVisible({ timeout: timeoutMs });
        return;
    }

    await expect(fab, "editor drill-down must expose the way back to chat").toBeVisible({
        timeout: timeoutMs,
    });
    await fab.click({ timeout: timeoutMs });
    await expect(sheet).toBeVisible({ timeout: timeoutMs });
    await expect(composer).toBeVisible({ timeout: timeoutMs });
}
