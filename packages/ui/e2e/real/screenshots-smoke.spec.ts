// lane: visual — single real-stack route smoke with one platform screenshot.
// timeout-exempt: single real-stack route smoke; no long-running journey
/**
 * Screenshot owner 收敛（task-2166 `prune-ui-screenshot-owner`）：
 * 完整路由截图矩阵由 `e2e/mock/screenshots.spec.ts` 持有；本文件只保留真实栈最小冒烟，
 * 证明真栈能启动、登录页可渲染。矩阵级视觉基线不再在 real 侧重复采集。
 */
import { expect, test } from "@playwright/test";
import { expectPlatformScreenshot } from "../helpers/visual";
import { EXPECT_TIMEOUT_MS } from "../timeouts";

test("real stack login page renders and captures a smoke screenshot", async ({ page }) => {
    const resp = await page.goto("/login", { waitUntil: "load" });
    expect(resp?.status()).toBe(200);
    await expect(page.locator("#app")).toBeVisible();
    await expect(page.locator("form[aria-busy]")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    const bodyTextLength = await page.evaluate(() => document.body.innerText.trim().length);
    expect(bodyTextLength, "login page rendered no text").toBeGreaterThan(0);
    await expectPlatformScreenshot(page, "real-login-smoke.png");
});

