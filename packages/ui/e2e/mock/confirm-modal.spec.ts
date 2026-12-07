import { expect, test } from "./helpers/mock-test";
import { setupMockAuth } from "./helpers/auth";
import { expectPlatformScreenshot } from "../helpers/visual";
import { waitForStableFrames } from "../helpers/frame-gate";

test.describe("ConfirmModal", () => {
    test.beforeEach(async ({ page }) => {
        // BL-318：同上（`base-modal.spec.ts`）—— 只塞 token 不桩接口会让首屏打真实请求吃 401。
        await setupMockAuth(page);
    });

    test("renders confirm dialog and captures snapshot", async ({ page }) => {
        await page.goto("/workspace");

        await page.evaluate(() => {
            const div = document.createElement("div");
            div.innerHTML = `
        <div class="fixed inset-0 z-50 flex items-center justify-center">
          <div class="fixed inset-0 bg-black/50"></div>
          <div class="relative z-10 w-full max-w-md rounded-xl border bg-card p-6 shadow-lg">
            <h3 class="text-base font-semibold mb-2">Confirm Delete</h3>
            <p class="text-sm text-muted-foreground mb-4">Delete "main.ts"? This cannot be undone.</p>
            <div class="flex justify-end gap-2 pt-2">
              <button class="px-3 py-1.5 text-sm rounded border hover:bg-accent">Cancel</button>
              <button class="px-3 py-1.5 text-sm rounded bg-destructive text-destructive-foreground hover:opacity-90">Delete</button>
            </div>
          </div>
        </div>
      `;
            document.body.appendChild(div);
        });
        await expect(page.getByText('Delete "main.ts"? This cannot be undone.')).toBeVisible();
        await waitForStableFrames(page);
        await expectPlatformScreenshot(page, "confirm-modal-delete.png");
    });
});
