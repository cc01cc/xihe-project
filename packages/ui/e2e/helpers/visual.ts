import {
    expect,
    test,
    type Locator,
    type Page,
    type PageAssertionsToHaveScreenshotOptions,
} from "@playwright/test";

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
