/**
 * WUI-054：工作区资源页不得把壳层主栏压成个位数像素。
 *
 * 这不是资源面板自己的宽度问题：reka 的 px 组若在首次注册时拿不到 group width，
 * layout 会一直停在 []，再把 panel defaultSize 直接当 flex-grow（缺省为 1）。
 * 旧读数是导航 336 : 主栏 1 ⇒ 1529px : 5px。断言放在真实浏览器几何上，
 * 单测只能证明 defaultSize 配置存在，证明不了布局真的分到了宽度。
 */
import { expect, test } from "./helpers/mock-test";
import { setupMockAuth } from "./helpers/auth";
import type { Page } from "@playwright/test";
import { EXPECT_TIMEOUT_MS } from "../timeouts";
import { waitForAnimationFrames } from "../helpers/frame-gate";

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const RESOURCES_PATH = `/workbench/${WORKSPACE_ID}/resources`;

interface ShellGeometry {
    mainWidth: number;
    navWidth: number;
    innerWidth: number;
    scrollWidth: number;
}

async function measure(page: Page): Promise<ShellGeometry | null> {
    return page.evaluate(() => {
        const main = document.querySelector<HTMLElement>("main#main-content");
        const nav = document.querySelector<HTMLElement>('[data-testid="sidebar"]');
        if (!main || !nav) return null;
        return {
            mainWidth: main.getBoundingClientRect().width,
            navWidth: nav.getBoundingClientRect().width,
            innerWidth: window.innerWidth,
            scrollWidth: document.documentElement.scrollWidth,
        };
    });
}

async function measureStable(page: Page): Promise<ShellGeometry> {
    const deadline = Date.now() + EXPECT_TIMEOUT_MS;
    let previous: ShellGeometry | null = null;
    while (Date.now() < deadline) {
        const current = await measure(page);
        if (
            current &&
            previous &&
            Math.abs(current.mainWidth - previous.mainWidth) < 0.5 &&
            Math.abs(current.navWidth - previous.navWidth) < 0.5 &&
            current.innerWidth === previous.innerWidth &&
            current.scrollWidth === previous.scrollWidth
        ) {
            return current;
        }
        previous = current;
        await waitForAnimationFrames(page);
    }
    throw new Error(
        "壳层几何在 " +
            EXPECT_TIMEOUT_MS +
            " ms 内未稳定；最后一次测量 = " +
            JSON.stringify(previous),
    );
}

for (const viewport of [
    { width: 1600, height: 1253 },
    { width: 1366, height: 768 },
] as const) {
    test(`WUI-054 resources ${viewport.width}x${viewport.height} keeps the main column usable`, async ({
        page,
    }) => {
        await page.setViewportSize(viewport);
        await setupMockAuth(page);
        await page.goto(RESOURCES_PATH);
        await expect(page.getByTestId("workspace-resources-view")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });

        const geometry = await measureStable(page);
        const detail =
            "mainWidth=" +
            geometry.mainWidth.toFixed(1) +
            " navWidth=" +
            geometry.navWidth.toFixed(1) +
            " innerWidth=" +
            geometry.innerWidth +
            " scrollWidth=" +
            geometry.scrollWidth;
        console.log(`[wui054] ${viewport.width}x${viewport.height}`, JSON.stringify(geometry));

        expect(geometry.mainWidth, "主栏宽应 > 800px；" + detail).toBeGreaterThan(800);
        expect(geometry.navWidth, "侧栏宽应 < 360px；" + detail).toBeLessThan(360);
        expect(geometry.scrollWidth, "页面不得横向溢出；" + detail).toBeLessThanOrEqual(
            geometry.innerWidth + 1,
        );
    });
}
