/**
 * 截图工具：视觉基线（`expectPlatformScreenshot`）与证据图（`captureEvidence`）。
 *
 * 两者同册的理由：都是「把 DOM 状态落成 PNG 并交回路径」，差别只在断言口径 ——
 * 基线比像素、证据只留痕。证据图曾单独成册，但唯一实现就是这里的截图管线。
 */
import { test, expect } from "@playwright/test";
import type { Page, Locator, PageAssertionsToHaveScreenshotOptions } from "@playwright/test";
import { mkdirSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

/**
 * 把「真浏览器截图」落盘到证据目录。
 *
 * 证据目录优先由 `XIHE_EVIDENCE_DIR` **显式注入**：主检出与各 worktree 到证据目录的
 * 相对深度不同（`packages/ui` 下一层数会变），写死相对路径在某个 checkout 里会静默落到
 * 错误位置或被当成「已取证」。
 *
 * 变量未注入时回退到 `<repo>/.local/evidence/e2e-auto`（`.local/` 已在 `.gitignore:95` 忽略）
 * 并打一行 WARN：用例不因环境缺省直接红，只有**截图落点**受影响，断言语义不变。
 * 需要把证据归到某一批验证时仍应显式注入。
 *
 * 截图是**证据**不是视觉基线：不进 `toHaveScreenshot` 比对（平台/字体差异），路径记进
 * 测试注解 `evidence`，供逐张复核。
 */

/** 本文件位于 `<repo>/packages/ui/e2e/helpers/` ⇒ 上跳四级即仓库根。 */
const REPO_ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "../../../..");

/** 未注入 `XIHE_EVIDENCE_DIR` 时的兜底落点（gitignored）。 */
const FALLBACK_EVIDENCE_DIR = resolve(REPO_ROOT, ".local/evidence/e2e-auto");

let warnedAboutFallback = false;

export async function captureEvidence(page: Page, name: string): Promise<void> {
    let directory = process.env.XIHE_EVIDENCE_DIR;
    if (!directory) {
        directory = FALLBACK_EVIDENCE_DIR;
        if (!warnedAboutFallback) {
            warnedAboutFallback = true;
            console.warn(
                "[evidence] XIHE_EVIDENCE_DIR is not set — evidence screenshots fall back to " +
                    `${FALLBACK_EVIDENCE_DIR} (.local/ is gitignored). Inject XIHE_EVIDENCE_DIR to ` +
                    "land them in a PLAN evidence directory.",
            );
        }
    }
    const target = resolve(directory, `${name}.png`);
    mkdirSync(dirname(target), { recursive: true });
    // `animations: "disabled"` 冻结 CSS 过渡（shimmer 等），否则截图拍到中间帧。
    await page.screenshot({ path: target, fullPage: true, animations: "disabled" });
    test.info().annotations.push({ type: "evidence", description: target });
}

type ScreenshotOptions = PageAssertionsToHaveScreenshotOptions;

export async function expectPlatformScreenshot(
    actual: Locator | Page,
    name: string | string[],
    options?: ScreenshotOptions,
): Promise<void> {
    if (process.platform !== "linux") {
        // 非 linux 平台**不许以 passed 的身份静默返回**：只 push 一条 annotation 就 return
        // 会让用例报 passed，而 matcher 一次都没执行（实测 Windows 9 passed / matcher 执行 0 次，
        // 且 skip 数两侧都是 0 ⇒ 从输出上完全分不出「比过了」和「没比」）。
        // 判据：**跳过与通过必须在输出上可区分**。
        // 这里记 skip：报告里 record skipped + 原因，`check:mock-baseline` 的 skipped 计数
        // 会把「Windows 上这批视觉断言根本没跑」显式计入基线
        // （见 mock-baseline.json 的 platformVisualSkips 说明与 mock-baseline-provenance.md）。
        test.skip(
            true,
            `视觉基线只在 linux 平台比较（e2e/helpers/visual.ts）；当前平台 ` +
                process.platform +
                `，matcher 未执行 ⇒ 记 skipped 而不是 passed`,
        );
        return;
    }

    await expect(actual).toHaveScreenshot(name, options);
}
