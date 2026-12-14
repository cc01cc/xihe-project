import { expect, test } from "./helpers/mock-test";
import { setupMockAuth } from "./helpers/auth";
import { expectPlatformScreenshot } from "../helpers/visual";
import { waitForStableFrames } from "../helpers/frame-gate";

test.describe("Toast notifications", () => {
    test.beforeEach(async ({ page }) => {
        await setupMockAuth(page);
        await page.goto("/workspace");
    });

    test("renders toast container on page", async ({ page }) => {
        // `[aria-live="polite"]` 不再是唯一命中：页面壳里另有 reka/路由的可访问性 live region，
        // 裸选择器会 strict-mode 冲突（实测 2 个）。判据收敛到 sonner 的 toaster 根节点本身
        // （容器 + 它的 live 语义），断言强度不降。
        const container = page.locator("[data-sonner-toaster]");
        await expect(container).toBeAttached();
        // live 语义在 sonner 的 `<section>` 上（toaster 是它的 `<ol>` 子节点），
        // 所以按「polite 的 live region 里挂着 toaster」断言，既不放宽也不误配其它 live region。
        await expect(
            page.locator('section[aria-live="polite"]').filter({ has: container }),
        ).toHaveCount(1);
    });

    test("displays success toast and captures snapshot", async ({ page }) => {
        // Inject toast elements directly to simulate display
        await page.evaluate(() => {
            document.getElementById("injected-toast-container")?.remove();
            const container = document.createElement("div");
            container.id = "injected-toast-container";
            container.setAttribute("aria-live", "polite");
            container.className = "fixed bottom-4 right-4 z-[9999] flex flex-col-reverse gap-2";
            const toast = document.createElement("div");
            toast.className =
                "max-w-xs rounded-lg px-4 py-3 text-sm shadow-lg border backdrop-blur-sm bg-green-50 dark:bg-green-950 border-green-200 dark:border-green-800 text-green-800 dark:text-green-200";
            toast.textContent = "File saved successfully";
            container.appendChild(toast);
            document.body.appendChild(container);
        });
        await expect(page.locator("#injected-toast-container")).toContainText(
            "File saved successfully",
        );
        await waitForStableFrames(page);
        await expectPlatformScreenshot(page, "toast-success.png");
    });

    test("displays error toast and captures snapshot", async ({ page }) => {
        await page.evaluate(() => {
            document.getElementById("injected-toast-container")?.remove();
            const container = document.createElement("div");
            container.id = "injected-toast-container";
            container.setAttribute("aria-live", "polite");
            container.className = "fixed bottom-4 right-4 z-[9999] flex flex-col-reverse gap-2";
            const toast = document.createElement("div");
            toast.className =
                "max-w-xs rounded-lg px-4 py-3 text-sm shadow-lg border backdrop-blur-sm bg-red-50 dark:bg-red-950 border-red-200 dark:border-red-800 text-red-800 dark:text-red-200";
            toast.textContent = "Connection failed. Please try again.";
            container.appendChild(toast);
            document.body.appendChild(container);
        });
        await expect(page.locator("#injected-toast-container")).toContainText(
            "Connection failed. Please try again.",
        );
        await waitForStableFrames(page);
        await expectPlatformScreenshot(page, "toast-error.png");
    });

    test("displays warning toast and captures snapshot", async ({ page }) => {
        await page.evaluate(() => {
            document.getElementById("injected-toast-container")?.remove();
            const container = document.createElement("div");
            container.id = "injected-toast-container";
            container.setAttribute("aria-live", "polite");
            container.className = "fixed bottom-4 right-4 z-[9999] flex flex-col-reverse gap-2";
            const toast = document.createElement("div");
            toast.className =
                "max-w-xs rounded-lg px-4 py-3 text-sm shadow-lg border backdrop-blur-sm bg-yellow-50 dark:bg-yellow-950 border-yellow-200 dark:border-yellow-800 text-yellow-800 dark:text-yellow-200";
            toast.textContent = "Storage space is running low";
            container.appendChild(toast);
            document.body.appendChild(container);
        });
        await expect(page.locator("#injected-toast-container")).toContainText(
            "Storage space is running low",
        );
        await waitForStableFrames(page);
        await expectPlatformScreenshot(page, "toast-warning.png");
    });
});
