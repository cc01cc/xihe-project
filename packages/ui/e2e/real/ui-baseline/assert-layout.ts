import { expect } from "@playwright/test";
import {
    alphaOf,
    BAND_SCAN_TOLERANCE_PX,
    CHROME_MAX_BANDS,
    CHROME_MAX_CONTENT_TOP,
    CHROME_ROW_HEIGHT_PX,
    COMPOSER_CENTER_BASELINE,
    COMPOSER_CENTER_TOLERANCE_PX,
    COMPOSER_MAX_VIEWPORT_RATIO,
    FIRST_CHROME_BAND_KEY,
    fmt,
    fmtRect,
    describeBands,
    type BaselineViewportContext,
} from "./contracts";

export function assertLayoutGate(ctx: BaselineViewportContext): void {
    const { layout, tag, theme, testInfo } = ctx;
    // 帧门结果先入账：8s 未收敛（a.finish() 强制定格）必须留痕，否则读数会被当成自然稳态
    if (!layout.frameGate.settled) {
        testInfo.annotations.push({
            type: "frame-gate",
            description: `${tag} 布局动画 8s 未收敛，已强制定格 ${layout.frameGate.finishedByForce} 个动画（读数标记为「已强制定格」）`,
        });
    }
    // 宽度取不到必须 fail（不 skip）：B3 的三条断言全部依赖这些宽度，0 值读数会让断言变成假绿
    const gateWidths = {
        sidebar: layout.sidebarBox?.w ?? null,
        main: layout.main?.w ?? null,
        composer: layout.composer?.w ?? null,
        composerInner: layout.composerInner?.w ?? null,
    };
    const missingWidths = Object.entries(gateWidths)
        .filter(([, w]) => w === null || w <= 0)
        .map(([key]) => key);
    expect
        .soft(
            missingWidths,
            `${tag} 帧门后仍有宽度取不到：${missingWidths.join(",") || "无"}（宽度 ${JSON.stringify(gateWidths)}，gate=${JSON.stringify(layout.frameGate)}）`,
        )
        .toHaveLength(0);

    expect
        .soft(
            layout.theme,
            `${tag} 主题未按预期生效（html.dark / xihe-theme=${String(layout.themeStorage)}）`,
        )
        .toBe(theme);
}

export function assertChrome(ctx: BaselineViewportContext): void {
    const { layout, tag, testInfo } = ctx;
    // ① 顶带层数与顶带高度（A1 修正口径：真机三档 3 条 / 96px，排除 settings-summary 后 2 条 / 64px、
    //    contentTop=97；断言常量取上限 ≤3 条，见文件头常量注释）
    expect
        .soft(
            layout.chromeBands.length,
            `${tag} ①顶带层数=${layout.chromeBands.length}（期望≤${CHROME_MAX_BANDS}）实测：${describeBands(layout.chromeBands)}（全量含 chat 列内行：${describeBands(layout.bands)}）`,
        )
        .toBeLessThanOrEqual(CHROME_MAX_BANDS);
    expect
        .soft(
            layout.chromeHeight,
            `${tag} ①顶带高度=${fmt(layout.chromeHeight)}px（期望≤${CHROME_MAX_CONTENT_TOP}px = ${CHROME_MAX_BANDS}×${CHROME_ROW_HEIGHT_PX}+8；消息视口起点 y=${fmt(layout.contentTop)}px）`,
        )
        .toBeLessThanOrEqual(CHROME_MAX_CONTENT_TOP);

    // ①A2（doc:34；task-120 改口径）：带层扫描必须覆盖到会话容器底边 —— **raw 段覆盖和**（含 ≤4px
    //    碎片）与 chromeHeight 之差 ≤1px。旧口径只累加 >4px 的带：1440 的导航带被 28px 行内项切成
    //    2/28/2，两侧各 2px 碎片被丢 ⇒ Σ带高 120 vs chromeHeight 124（task-117 **历史读数**，该带已由
    //    task-118 移除，现 chromeHeight=64），红的是量测口径不是产品缺口
    //    （task-117 归因）。碎片单列 chromeSlivers；Σ(>4px) 仅保留为诊断读数，不再参与判据。
    const chromeBandSum = layout.chromeBands.reduce((sum, band) => sum + band.h, 0);
    const bandScanGap = Math.max(0, layout.chromeHeight - layout.chromeCoverage);
    expect
        .soft(
            bandScanGap,
            `${tag} ①A2 带层扫描缺口 ${fmt(bandScanGap)}px（实测 raw 覆盖=${fmt(layout.chromeCoverage)}，chromeHeight=${fmt(layout.chromeHeight)}，≤4px 碎片 ${layout.chromeSlivers.length} 段：${describeBands(layout.chromeSlivers) || "无"}；无主（只命中裸标签、不计入覆盖）${layout.chromeUnattributed.length} 段：${describeBands(layout.chromeUnattributed) || "无"}；旧口径 Σ(>4px 带高)=${fmt(chromeBandSum)} 仅作诊断；阈值 ≤${BAND_SCAN_TOLERANCE_PX}px 归属卡 task-102 F-8/A2）实测带：${describeBands(layout.chromeBands)}`,
        )
        .toBeLessThanOrEqual(BAND_SCAN_TOLERANCE_PX);

    // ① 首带必须是常驻 chrome 带（task-98 ② 的会话页口径由 task-118 改写）：会话页没有工作区级
    //    导航带，首带 = 容器页签行；带名集合随断点变化 ⇒ 只钉首带，不硬编码整条带名序列。
    expect
        .soft(
            layout.chromeBands[0]?.key,
            `${tag} ①首带=${String(layout.chromeBands[0]?.key)}（期望 ${FIRST_CHROME_BAND_KEY}）实测：${describeBands(layout.chromeBands)}`,
        )
        .toBe(FIRST_CHROME_BAND_KEY);

    // ① 运行态横幅只记账、不判红，但不得压缩 composer 可视高度（task-98 ①）
    if (layout.chromeNotice > 0) {
        testInfo.annotations.push({
            type: "sse-notice",
            description: `${tag} 出现 ${fmt(layout.chromeNotice)}px 的 sse-subscriber-limit-notice（测试产物，已从 chromeHeight 扣除，不判红）`,
        });
        console.log(`[ui-baseline] ${tag} 横幅 ${fmt(layout.chromeNotice)}px 已记账`);
    }
    const composerClippedPx =
        layout.composer && layout.composerVisibleH !== null
            ? layout.composer.h - layout.composerVisibleH
            : 0;
    expect
        .soft(
            composerClippedPx,
            `${tag} ①composer 被裁掉 ${fmt(composerClippedPx)}px（横幅/顶带不得压缩 composer 可视高度：composer ${fmtRect(layout.composer)} 可见 ${fmt(layout.composerVisibleH)}px，视口 ${layout.viewport.h}px）`,
        )
        .toBeLessThanOrEqual(0.5);
}

export async function assertComposer(ctx: BaselineViewportContext): Promise<void> {
    const { page, layout, tag, vp } = ctx;
    // ② composer 块高 / 视口高（A3；task-9 后现状 12.33%@1920×1080 / 14.80%@1440×900，绑定档是 900）
    const composerRatio = layout.composer ? layout.composer.h / layout.viewport.h : Number.NaN;
    expect
        .soft(
            composerRatio,
            `${tag} ②composer 块高 ${fmt(layout.composer?.h)}px / 视口 ${layout.viewport.h}px = ${fmt(composerRatio * 100)}%（期望≤${COMPOSER_MAX_VIEWPORT_RATIO * 100}%）行：${layout.composerRows.map((row) => `${row.tid ?? "?"}:${fmt(row.h)}`).join(" ")}`,
        )
        .toBeLessThanOrEqual(COMPOSER_MAX_VIEWPORT_RATIO);

    // ②C3（doc:44）：composer 块的**不透明底盘** + 内层 tint 对齐 token（DSD-1462 裁定后的判据形态）。
    //    DSD-1462 定性：容器 bg-muted/30（alpha 0.3）是刻意设计——浅灰 tint 叠在不透明底盘上，属同一方案包，不按缺口修。
    //    所以 doc:44 真正要守的东西拆成两层，任意一层漂移都会红（不是把阈值抹掉）：
    //      a) composer 根（data-testid=chat-composer）背景 alpha 必须 = 1 —— 块本身不透，消息列表不会从 composer 下方透出；
    //      b) 内层 tint 必须是 --muted 的 30%（bg-muted/30）—— 对齐 DSD-1462 方案包，改成 /10、/60 或换 token 都算偏离设计。
    //    现状 InputArea.vue:1985 的 bg-muted/30 与根 bg-background 都在；行号历史 :1883 → :1970 → :1985（定位不稳按类名 bg-muted/30 grep）。
    const composerBgs = await page
        .evaluate(() => {
            const root = document.querySelector('[data-testid="chat-composer"]');
            let el: Element | null = document.querySelector('[data-testid="chat-input"]');
            let tint: { color: string; depth: number; tid: string | null } | null = null;
            for (let depth = 0; depth < 6 && el; depth += 1) {
                el = el.parentElement;
                if (!el) break;
                const bg = getComputedStyle(el).backgroundColor;
                if (!bg || bg === "transparent" || bg === "rgba(0, 0, 0, 0)") continue;
                tint = { color: bg, depth, tid: el.getAttribute("data-testid") };
                break;
            }
            return {
                rootColor: root ? getComputedStyle(root).backgroundColor : null,
                tint,
            };
        })
        .catch(() => null);
    const composerRootAlpha = composerBgs?.rootColor ? alphaOf(composerBgs.rootColor) : null;
    const composerTintAlpha = composerBgs?.tint ? alphaOf(composerBgs.tint.color) : null;
    expect
        .soft(
            composerRootAlpha,
            `${tag} ②C3a composer 根背景必须不透明：实测 ${String(composerBgs?.rootColor ?? "取不到")}（alpha ${String(composerRootAlpha)}，期望 1；DSD-1462 后内层 tint 允许半透明，底盘不允许）`,
        )
        .toBe(1);
    expect
        .soft(
            composerTintAlpha,
            `${tag} ②C3b composer 内层 tint 必须等于设计值 0.3（bg-muted/30，DSD-1462）：实测 ${String(composerBgs?.tint?.color ?? "无 tint 层")}（alpha ${String(composerTintAlpha)}，第 ${String(composerBgs?.tint?.depth ?? "-")} 层 ${String(composerBgs?.tint?.tid ?? "-")}）`,
        )
        .toBeCloseTo(0.3, 1);

    // ③a composer 在主列内水平居中（B3-①，Lead 修订：全视口判内盒中心 vs workspace-main 中心）。
    //     外框是主列全宽，必须用内层 max-w-4xl 盒算；主列 rect 取不到/宽 0 时 fail 并写清原因（不 skip）。
    const main = layout.main;
    const mainUsable = main !== null && main.w > 0;
    if (layout.composerInner && mainUsable) {
        const box = layout.composerInner;
        const boxCenter = box.x + box.w / 2;
        const mainCenter = main.x + main.w / 2;
        const centerDeviation = Math.abs(boxCenter - mainCenter);
        expect
            .soft(
                centerDeviation,
                `${tag} ③a composer 中心偏离主列中心 ${fmt(centerDeviation)}px（期望≤${COMPOSER_CENTER_TOLERANCE_PX}；改前基线 ${fmt(COMPOSER_CENTER_BASELINE[vp.name])}px，本屏偏离基线 ${fmt(centerDeviation - (COMPOSER_CENTER_BASELINE[vp.name] ?? 0))}px）内盒 ${fmtRect(box)} 中心 ${fmt(boxCenter)}，主列 ${fmtRect(main)} 中心 ${fmt(mainCenter)}`,
            )
            .toBeLessThanOrEqual(COMPOSER_CENTER_TOLERANCE_PX);
    } else {
        // 明确 fail（旧写法 `expect(对象).not.toBeNull()` 恒真 = 假绿，已修）
        expect
            .soft(
                {
                    composerInner: layout.composerInner,
                    main,
                    frameGate: layout.frameGate,
                },
                `${tag} ③a 取不到 composer 内盒或 workspace-main 主列（rect.w>0 校验失败；audit-1 报过主列 0 宽采样异常，task-82 定因为 Splitter 过渡帧，现已在读数前过帧门）`,
            )
            .toBeNull();
    }

    // ③b 死区平衡（B3-②，**task-67 r5 口径**，Lead 2026-11-20 00:46 裁定）：
    // 旧口径「1920 展开态右死区 ≤40px」在 896 定宽下数学不可达（最小 130.81），已废；
    // 现在只判「右死区 ≈ (主列宽 − 内盒宽) / 2」⇒ 左右余量相等。居中本身由 ③a 判，
    // 这条判的是「余量没有全堆在右边 / 没有贴左」。三档视口都判，不再依赖「1920 必须展开右栏」。
    if (layout.composerInner && mainUsable) {
        const box = layout.composerInner;
        const rightDeadZone = main.x + main.w - (box.x + box.w);
        const balancedDeadZone = (main.w - box.w) / 2;
        const deadZoneDeviation = Math.abs(rightDeadZone - balancedDeadZone);
        expect
            .soft(
                deadZoneDeviation,
                `${tag} ③b 右死区 ${fmt(rightDeadZone)}px 对等分余量 ${fmt(balancedDeadZone)}px（= (${fmt(main.w)} − ${fmt(box.w)}) / 2）偏差 ${fmt(deadZoneDeviation)}px，期望≤${COMPOSER_CENTER_TOLERANCE_PX}（task-67 r5：不判绝对上限；内盒 ${fmtRect(box)}，主列 ${fmtRect(main)}）`,
            )
            .toBeLessThanOrEqual(COMPOSER_CENTER_TOLERANCE_PX);
    } else {
        // 取不到内盒/主列时明确 fail（不 skip），与 ③a 同口径
        expect
            .soft(
                { composerInner: layout.composerInner, main },
                `${tag} ③b 取不到 composer 内盒或 workspace-main 主列（rect.w>0 校验失败）`,
            )
            .toBeNull();
    }
}
