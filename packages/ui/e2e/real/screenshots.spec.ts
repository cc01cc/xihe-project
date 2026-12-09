// timeout-exempt: single real-stack route smoke
// lane: 视觉基线 lane（linux 侧维护）—— mock owner（`e2e/mock/screenshots.spec.ts`）持完整矩阵；
// 本文件在 task-2166 `prune-ui-screenshot-owner` 中收敛为最小冒烟，
// 供 `config/e2e-batches.jsonc` 的 evidence 批次继续引用。
import { test, expect } from "@playwright/test";
import { expectPlatformScreenshot } from "../helpers/visual";
import { LONG_TIMEOUT_MS } from "../timeouts";

test("real-login renders and captures a smoke screenshot", async ({ page }) => {
    const resp = await page.goto("/login", { waitUntil: "load", timeout: LONG_TIMEOUT_MS });
    expect(resp?.status()).toBe(200);
    await expect(page.locator("#app")).toBeVisible();
    const gate = page.locator("form[aria-busy]").first();
    await expect(gate).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    const gateBox = await gate.boundingBox();
    expect(gateBox, "login form has no layout box").not.toBeNull();
    expect((gateBox?.width ?? 0) * (gateBox?.height ?? 0)).toBeGreaterThan(1000);
    const bodyTextLength = await page.evaluate(() => document.body.innerText.trim().length);
    expect(bodyTextLength, "login page rendered no text").toBeGreaterThan(0);
    await page.evaluate(() => document.fonts.ready.then(() => true));
    await expectPlatformScreenshot(page, "real-login-smoke.png");
});
