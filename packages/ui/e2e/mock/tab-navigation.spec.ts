import { expect, test } from "./helpers/mock-test";
import { setupMockAuth } from "./helpers/auth";
import { expectPlatformScreenshot } from "../helpers/visual";
import { waitForStableFrames } from "../helpers/frame-gate";

test.describe("Keyboard accessibility", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
        await page.goto("/workspace");
        await page.waitForLoadState("load");
    });

    test("tab navigates through interactive elements", async ({ page }) => {
        await page.locator("button").first().focus();
        // Press Tab multiple times and verify focus moves
        for (let i = 0; i < 5; i++) {
            await page.keyboard.press("Tab");
            const focused = page.locator(":focus");
            await expect(focused).toBeAttached();
        }
    });

    test("focus-visible ring is visible on focused elements", async ({ page }) => {
        await page.locator("button").first().focus();
        await page.keyboard.press("Tab");
        const focused = page.locator(":focus-visible");
        await expect(focused).toBeAttached();
    });

    test("focused button captured in snapshot", async ({ page }) => {
        await page.keyboard.press("Tab");
        await waitForStableFrames(page);
        await expectPlatformScreenshot(page, "tab-focus-new-chat.png");
    });
});
