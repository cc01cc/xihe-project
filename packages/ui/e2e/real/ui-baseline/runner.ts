import type { Page, TestInfo } from "@playwright/test";
import { mkdirSync } from "node:fs";
import path from "node:path";
import { assertChrome, assertComposer, assertLayoutGate } from "./assert-layout";
import { runDockAssertions } from "./assert-dock";
import { runFocusAssertions } from "./assert-focus";
import { runSidebarAssertions } from "./assert-sidebar";
import { runWorkspaceRouteAssertions } from "./assert-workspace-routes";
import {
    SHOT_DIR,
    OUT_FILE,
    fmt,
    unique,
    type BaselineRecord,
    type BaselineViewport,
    type BaselineViewportContext,
    type Theme,
} from "./contracts";
import { readLayout } from "./layout-reader";
import { ensureZeroNotice, loginViaForm, openChatSurface, persist } from "./session-setup";

async function captureShot(page: Page, testInfo: TestInfo, name: string): Promise<void> {
    mkdirSync(SHOT_DIR, { recursive: true });
    const file = path.join(SHOT_DIR, `${name}.png`);
    await page.screenshot({ path: file, fullPage: false });
    await testInfo.attach(name, { path: file, contentType: "image/png" });
}

/** 一屏一 page：跑完一个视口的全部断言后关掉该 page，保证同一时刻只有一个页面订阅 SSE。 */
export async function runMatrix(
    rootPage: Page,
    theme: Theme,
    testInfo: TestInfo,
    viewports: readonly BaselineViewport[],
): Promise<void> {
    const records: BaselineRecord[] = [];

    await loginViaForm(rootPage);
    // 主题落盘形态是裸值（stores/settings.ts:52-58），不走 JSON 引号形态；
    // 挂在 context 上而不是 page 上，后开的每视口 page 才会自动继承主题初始化脚本。
    await rootPage.context().addInitScript((value: string) => {
        try {
            window.localStorage.setItem("xihe-theme", value);
        } catch {
            /* 隐私模式下 localStorage 不可写时忽略，断言会以主题不符暴露 */
        }
    }, theme);

    let chatUrl: string | null = null;
    for (const [index, vp] of viewports.entries()) {
        // 每视口新开 page（同 context 复用登录态）：旧 page 先关，避免多页签累积 SSE 订阅把 37px 横幅顶出来
        const page = index === 0 ? rootPage : await rootPage.context().newPage();
        await page.setViewportSize({ width: vp.width, height: vp.height });
        const tag = `${vp.name}-threed${theme}`;
        chatUrl = await openChatSurface(page, chatUrl);
        // 零横幅（task-98 ①）：先让运行态 SSE 横幅退场再读数；仍未退场则按 chromeNotice 记账，不判红
        const noticeState = await ensureZeroNotice(page);
        if (!noticeState.cleared) {
            console.log(
                `[ui-baseline] ${tag} 横幅 reload=${noticeState.reloaded} 后仍在，按记账口径处理`,
            );
        }
        const layout = await readLayout(page);
        // 先落盘再断言：软断言失败 / 后续视口中断都不会丢已测读数
        const record: BaselineRecord = {
            viewport: vp.name,
            theme,
            layout,
            focus: null,
            dock: null,
        };
        records.push(record);
        persist(theme, records);

        const ctx: BaselineViewportContext = { page, theme, testInfo, vp, tag, layout };
        assertLayoutGate(ctx);
        assertChrome(ctx);
        await assertComposer(ctx);

        const focus = await runFocusAssertions(ctx);
        const dock = await runDockAssertions(ctx);
        await runSidebarAssertions(ctx);

        record.focus = focus;
        record.dock = dock;
        persist(theme, records);
        console.log(`[ui-baseline] ${tag} 完成`);
        if (vp.name === "1920x1080") {
            await captureShot(page, testInfo, `ui-baseline-${theme}-1920x1080`);
            await runWorkspaceRouteAssertions(ctx);
        }

        // 下一屏由 openChatSurface 重新装载同一会话 URL，上一屏的交互（如打开右栏）随之复位
        // 本视口读数已落盘/截图完毕，立刻关掉临时 page：零横幅基线要求同一时刻只有一个 SSE 订阅者
        if (page !== rootPage) await page.close();
    }

    persist(theme, records);
    await testInfo.attach(`ui-baseline-${theme}-readings`, {
        body: JSON.stringify(records, null, 2),
        contentType: "application/json",
    });
    console.log(`[ui-baseline] ${theme} 读数已写入 ${OUT_FILE}`);
    console.log(
        unique(
            records.map(
                (record) =>
                    `${record.viewport}: bands=${record.layout.bands.length} notice=${fmt(record.layout.chromeNotice)} top=${fmt(record.layout.contentTop)} composerH=${fmt(record.layout.composer?.h)} ratio=${fmt(((record.layout.composer?.h ?? 0) / record.layout.viewport.h) * 100)}% dockOpen=${record.layout.dockOpen} rightTabs=${record.layout.rightTabs}`,
            ),
        ).join("\n"),
    );
}
