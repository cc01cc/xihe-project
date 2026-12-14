/**
 * P1 mobile repair (390×844): the conversation is the first screen, not a blank editor
 * behind a FAB. These assertions are DOM/geometry based — no screenshots.
 */
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { installSessionGrantAndAuditStubs } from "./helpers/auth-grant-audit";
import { fulfilJson } from "./helpers/route-stubs";

const MOBILE = { width: 390, height: 844 };
const SESSION_ID = "mobile-chat-first";
const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";

test.describe("390×844 session first screen", () => {
    test.use({ viewport: MOBILE });

    test("chat is the visible first screen; editor is not the body", async ({ page }) => {
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title: "Mobile chat" }] });
        // `setupMockSessions` 的 `**/api/v1/sessions/**` 兜底后注册、优先生效，会盖掉
        // `setupMockAuth` 挂的 `GET /sessions/{id}/grant` 桩 ⇒ 会话配置/成员面真 404，
        // 三通道 page-failures 门把用例判红（几何断言其实全过）。授权桩在会话夹具后重挂。
        await installSessionGrantAndAuditStubs(page);
        await page.goto(`/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`);

        await expect(page.getByTestId("workspace-workbench-mobile")).toBeVisible();
        await expect(page.getByTestId("chat-composer")).toBeVisible();
        await expect(page.getByTestId("chat-input")).toBeVisible();
        await expect(page.getByText("从文件树选择文件")).toHaveCount(0);

        const firstScreen = await page.evaluate(() => {
            const conversation = document.querySelector('[data-testid="workspace-conversation"]');
            const composer = document.querySelector('[data-testid="chat-composer"]');
            const input = document.querySelector('[data-testid="chat-input"]');
            const fab = document.querySelector('[data-testid="mobile-chat-open"]');
            if (!conversation || !composer || !input) return null;
            const c = conversation.getBoundingClientRect();
            const i = input.getBoundingClientRect();
            const f = fab?.getBoundingClientRect() ?? null;
            return {
                conversation: { x: c.x, y: c.y, width: c.width, height: c.height },
                input: { x: i.x, y: i.y, width: i.width, height: i.height },
                fab: f ? { x: f.x, y: f.y, width: f.width, height: f.height } : null,
                fabCoversInput: f
                    ? f.x < i.x + i.width &&
                      f.x + f.width > i.x &&
                      f.y < i.y + i.height &&
                      f.y + f.height > i.y
                    : false,
            };
        });

        expect(firstScreen).not.toBeNull();
        expect(firstScreen!.conversation.width).toBeGreaterThan(0);
        expect(firstScreen!.conversation.height).toBeGreaterThan(0);
        expect(firstScreen!.input.y + firstScreen!.input.height).toBeLessThanOrEqual(
            MOBILE.height + 0.5,
        );
        // The fallback FAB is gone while the chat is already the primary surface.
        expect(firstScreen!.fab).toBeNull();
    });

    test("members entry never stacks a second modal over the primary chat", async ({ page }) => {
        await setupMockAuth(page);
        await setupMockSessions(page, { sessions: [{ id: SESSION_ID, title: "Mobile chat" }] });
        await installSessionGrantAndAuditStubs(page);
        // Seed zero-agent roster (the modal-stacking repro) through the public contract.
        await page.route(`**/api/v1/sessions/${SESSION_ID}/participants*`, (route) =>
            fulfilJson(route, {
                participants: [],
                capabilities: { view: true, manage: true, mention: true, speakAs: true },
            }),
        );
        await page.goto(`/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`);

        // Primary chat is already visible. The members entry must remain an explicit action
        // and must not auto-open a second modal over the composer.
        await expect(page.getByTestId("chat-input")).toBeVisible();
        await expect(page.getByTestId("mobile-members-sheet")).toHaveCount(0);
        await expect(page.getByTestId("mobile-members-sheet")).toHaveCount(0);

        const entry = page.getByTestId("members-entry-mobile");
        await expect(entry).toBeVisible();
        await entry.click();
        await expect(entry).toHaveAttribute("aria-expanded", "true");
        await expect(page.getByTestId("mobile-members-sheet")).toBeVisible();
        await expect(page.getByTestId("mobile-members-sheet-count")).toHaveText("0");

        // The FAB (if any fallback remains on another entry) must not cover the composer.
        const layout = await page.evaluate(() => {
            const input = document.querySelector('[data-testid="chat-input"]');
            const fab = document.querySelector('[data-testid="mobile-chat-open"]');
            if (!input) return null;
            const i = input.getBoundingClientRect();
            const f = fab?.getBoundingClientRect() ?? null;
            return {
                fabVisible: f !== null,
                overlap: f
                    ? f.x < i.x + i.width &&
                      f.x + f.width > i.x &&
                      f.y < i.y + i.height &&
                      f.y + f.height > i.y
                    : false,
            };
        });
        expect(layout).not.toBeNull();
        expect(layout!.fabVisible).toBe(false);
        expect(layout!.overlap).toBe(false);

        await page.keyboard.press("Escape");
        await expect(page.getByTestId("mobile-members-sheet")).toHaveCount(0);
        await expect(page.getByTestId("chat-input")).toBeVisible();
    });
});
