/**
 * UI 基线断言集（dock / focus / layout / sidebar / workspace-route 五个断言组，合一个模块）。
 */
import { expect } from "@playwright/test";
import {
    CHROME_MAX_CONTENT_TOP,
    DOCK_TOGGLE_LEGACY_TESTID,
    DOCK_TOGGLE_TESTID,
    HIT_MIN_PX,
    RETIRED_PANEL_ICON_SELECTOR,
    fmt,
    FOCUS_RING_MAX_LAYERS,
    alphaOf,
    BAND_SCAN_TOLERANCE_PX,
    CHROME_MAX_BANDS,
    CHROME_ROW_HEIGHT_PX,
    COMPOSER_CENTER_BASELINE,
    COMPOSER_CENTER_TOLERANCE_PX,
    COMPOSER_MAX_VIEWPORT_RATIO,
    FIRST_CHROME_BAND_KEY,
    fmtRect,
    describeBands,
    ACTION_CLUSTER_MIN_PX,
    MENU_ROW_MIN_HEIGHT_PX,
    MENU_ROW_MIN_WIDTH_PX,
    NAV_YIELD_MAX_PX,
} from "./contracts";
import type { BaselineViewportContext, DockReading, FocusReading } from "./contracts";
import { readFocusChain, readNewChatAnchor, readSessionsCount, tabToChatInput } from "./readers";

export async function runDockAssertions(ctx: BaselineViewportContext): Promise<DockReading> {
    const { page, layout, tag } = ctx;
    // ⑤ 右栏折叠态的开合控件（D1 修正沿革：当时以为缺的是**单一 toggle**，逐面板开合图标簇曾是
    //    独立组件；该图标簇不存在（组件本体一并删除）—— 面板开合
    //    只剩右栏容器 WorkspaceDock.vue 的页签行与 `workspace-dock-toggle`（WorkspaceWorkbench.vue:1241
    //    渲染），本段判据即按这两处判。D2：折叠后整列含页签行不渲染、无展开把手 ⇒ dock-open 命中 0）
    // 开合判据：唯一 + 可见 + 可开；rail 内只剩 28px 展开按钮：
    // 折叠态 ⇒ 开合图标唯一、可见、可点开，且**必须位于顶栏右侧常驻区、不得落在右栏 DOM 子树内**；
    // 展开态 ⇒ 顶部六面板图标退场，且点已激活页签不关整列。
    // ⑤ 右栏单一开合图标（位置口径：
    //    展开态也要判位置、不用「页面上任意 aria-pressed」判展开、
    //    六面板图标改用**计数**判据（不按 rect 猜可见性）、判 aria-pressed 翻转。
    //    现状产品侧没有 workspace-dock-toggle / dock-rail ⇒ 折叠态那一串断言改前必红。）
    let dock: DockReading;
    const collapsed = layout.rightTabs === 0;
    const dockToggle = page.locator(`[data-testid="${DOCK_TOGGLE_TESTID}"]`);
    const dockTogglePressed = page.locator(`[data-testid="${DOCK_TOGGLE_TESTID}"][aria-pressed]`);
    const toggleCount = await dockToggle.count();
    const togglePressedCount = await dockTogglePressed.count();
    const legacyToggleCount = await page
        .locator(`[data-testid="${DOCK_TOGGLE_LEGACY_TESTID}"]`)
        .count();
    const railCount = await page.locator('[data-testid="dock-rail"]').count();
    const toggleBox = toggleCount > 0 ? await dockToggle.first().boundingBox() : null;
    const toggleInRightPanel =
        toggleCount > 0
            ? await dockToggle
                  .first()
                  .evaluate((el) => el.closest('[data-container="right"]') !== null)
            : null;
    // D1：开合图标唯一且带 aria-pressed（旧键 dock-open 的命中数只作诊断打印）
    expect
        .soft(
            togglePressedCount,
            `${tag} ⑤D1 单一开合图标 [data-testid=${DOCK_TOGGLE_TESTID}][aria-pressed] 命中 ${togglePressedCount} 个（实测 ${togglePressedCount}，阈值 =1；旧键 ${DOCK_TOGGLE_LEGACY_TESTID} 命中 ${legacyToggleCount} 归属卡 task-102 D1）`,
        )
        .toBe(1);
    // D2：不得出现 rail 竖条（不存在「折叠态留 40±2px 把手」）
    expect
        .soft(
            railCount,
            `${tag} ⑤D2 出现 dock-rail 竖条 ${railCount} 个（实测 ${railCount}，阈值 0 归属卡 task-73 D2）`,
        )
        .toBe(0);
    // 图标必须在顶栏常驻区、不得落在右栏 DOM 子树内 —— 折叠与展开两态同判
    expect
        .soft(
            toggleInRightPanel,
            `${tag} ⑤rev5 开合图标落在右栏 DOM 子树内（实测 ${String(toggleInRightPanel)}，阈值 false；无图标时为 null 归属卡 task-102 F-3）`,
        )
        .toBe(false);
    let opened = false;
    if (collapsed) {
        const toggleVisible = toggleCount > 0 ? await dockToggle.first().isVisible() : false;
        expect
            .soft(
                toggleVisible,
                `${tag} ⑤D2 折叠态开合图标不可见（实测 visible=${toggleVisible}，阈值 true 归属卡 task-73 D2）`,
            )
            .toBe(true);
        const toggleMin = Math.min(toggleBox?.width ?? 0, toggleBox?.height ?? 0);
        expect
            .soft(
                toggleMin,
                `${tag} ⑤D2 折叠态开合图标命中区 ${toggleBox ? `${fmt(toggleBox.width)}×${fmt(toggleBox.height)}` : "无"}（实测 min=${fmt(toggleMin)}，阈值 ≥${HIT_MIN_PX}×${HIT_MIN_PX} 归属卡 task-73 D2）`,
            )
            .toBeGreaterThanOrEqual(HIT_MIN_PX);
        const inTopBar =
            toggleBox !== null && toggleBox.y + toggleBox.height / 2 <= CHROME_MAX_CONTENT_TOP;
        expect
            .soft(
                inTopBar,
                `${tag} ⑤rev5 折叠态开合图标不在顶栏常驻区（中心 y=${fmt(toggleBox ? toggleBox.y + toggleBox.height / 2 : null)}，上限 ${CHROME_MAX_CONTENT_TOP}px，rect=${toggleBox ? `${fmt(toggleBox.width)}×${fmt(toggleBox.height)}@(${fmt(toggleBox.x)},${fmt(toggleBox.y)})` : "无"} 归属卡 task-102 F-3）`,
            )
            .toBe(true);
        let pressedBefore: string | null = null;
        let pressedAfter: string | null = null;
        if (togglePressedCount > 0) {
            pressedBefore = await dockTogglePressed.first().getAttribute("aria-pressed");
            await dockTogglePressed.first().click();
            await page.waitForTimeout(200);
            pressedAfter = await dockTogglePressed
                .first()
                .getAttribute("aria-pressed")
                .catch(() => null);
            opened =
                (await page
                    .locator('[data-testid="workspace-container-tabs"][data-container="right"]')
                    .count()) > 0;
        }
        // 点击必须翻转 aria-pressed（不翻转等于没有开关）
        expect
            .soft(
                pressedBefore !== pressedAfter,
                `${tag} ⑤D1 点击开合图标后 aria-pressed 未翻转（实测 before=${String(pressedBefore)} after=${String(pressedAfter)}，阈值 翻转 归属卡 task-102 D1）`,
            )
            .toBe(true);
        expect
            .soft(
                opened,
                `${tag} ⑤D2 点击开合图标后右侧容器页签未出现（实测 opened=${opened}，阈值 true 归属卡 task-73 D2）`,
            )
            .toBe(true);
        dock = {
            collapsed,
            openControlHit: toggleCount,
            opened,
            inRightPanel: toggleInRightPanel,
            inTopBar,
            toggleCount,
            togglePressedCount,
            pressedBefore,
            pressedAfter,
            railCount,
        };
    } else {
        // 展开态顶部不得再有六颗桌面面板图标 —— 数六个**精确 id**（全仓退役 ⇒ 期望 0），
        // 不再用前缀 workspace-toolbar-*：该前缀恒命中移动态控件与文件面板折叠钮（口径见 RETIRED_PANEL_ICON_IDS 注释）。
        const panelIconCount = await page.locator(RETIRED_PANEL_ICON_SELECTOR).count();
        const toolbarPrefixDomCount = await page
            .locator('[data-testid^="workspace-toolbar-"]')
            .count();
        expect
            .soft(
                panelIconCount,
                `${tag} ⑤F5' 展开态顶部仍有 ${panelIconCount} 个已退役面板图标（阈值 0；前缀 workspace-toolbar-* 的 DOM 共 ${toolbarPrefixDomCount} 个 = 移动态控件 + 文件面板折叠钮，不计入判据；rect 可见读数 ${layout.visiblePanelIcons.join(",") || "无"} 归属卡 task-102 F5'）`,
            )
            .toBe(0);
        // 墓碑门（数已退役 id = 0）天然趋于恒真 —— id 删干净后就永远为 0，
        // 挡不住「换一套新图标簇回来」。故配一条**正向**锚点：展开态唯一开合入口
        // [data-testid=workspace-dock-toggle] 恰好 1 个且 aria-pressed="true"（= 右栏当前展开；
        // 控件由 WorkspaceWorkbench.vue:1241 渲染，:aria-pressed="dockOpen"）。
        // 与 mock 侧「唯一开合入口 = 1」同口径：入口被复制成两个、被换成第二套面板图标簇、
        // 或 aria-pressed 与展开态脱钩，本条立刻红。
        const expandedToggle = page.locator(
            `[data-testid="${DOCK_TOGGLE_TESTID}"][aria-pressed="true"]`,
        );
        const expandedToggleCount = await expandedToggle.count();
        expect
            .soft(
                expandedToggleCount,
                `${tag} ⑤F5' 展开态唯一开合入口 [data-testid=${DOCK_TOGGLE_TESTID}][aria-pressed=true] 命中 ${expandedToggleCount} 个（阈值 =1；D-1907 图标簇收敛后唯一入口 = 该开合图标，旧六图标 testid 见 RETIRED_PANEL_ICON_IDS 期望 0；归属卡 task-24）`,
            )
            .toBe(1);
        // D4：点已激活的 right 页签不得关整列
        const activeTab = page.locator('[data-testid^="dock-tab-"][aria-selected="true"]');
        const activeTabHit = await activeTab.count();
        expect
            .soft(
                activeTabHit,
                `${tag} ⑤D4 找不到已激活的右侧页签（dock-tab-*[aria-selected=true]）实测 ${activeTabHit}，阈值 ≥1 归属卡 task-88 D4`,
            )
            .toBeGreaterThanOrEqual(1);
        let staysOpen = false;
        if (activeTabHit > 0) {
            await activeTab.first().click();
            staysOpen =
                (await page
                    .locator('[data-testid="workspace-container-tabs"][data-container="right"]')
                    .count()) > 0;
        }
        expect
            .soft(
                staysOpen,
                `${tag} ⑤D4 点击已激活页签后整列被关闭（实测 staysOpen=${staysOpen}，阈值 true 归属卡 task-88 D4）`,
            )
            .toBe(true);
        dock = {
            collapsed,
            openControlHit: toggleCount,
            opened: staysOpen,
            inRightPanel: toggleInRightPanel,
            inTopBar: null,
            toggleCount,
            togglePressedCount,
            railCount,
            panelIconCount,
            staysOpen,
        };
    }
    return dock;
}

export async function runFocusAssertions(
    ctx: BaselineViewportContext,
): Promise<FocusReading | null> {
    const { page, vp, tag, testInfo } = ctx;
    // ④ 焦点环层数（B1；只用键盘进入，现状 border 1px + ring 2px 双层）
    let focus: FocusReading | null = null;
    if (vp.name === "1920x1080") {
        await page.locator('[data-testid="chat-input"]').click();
        await page.locator("body").click({ position: { x: 2, y: 2 } });
        const presses = await tabToChatInput(page);
        // 「未到达」不能写成 presses >= 0：tabToChatInput 未到达时返回 -1，
        // 该分支恒真（假绿）；改为无条件判「至少 1 次 Tab 就到得了 chat-input」。
        expect
            .soft(
                presses,
                `${tag} ④键盘 Tab 到达 chat-input 用了 ${presses} 次（实测 ${presses}，阈值 ≥1；-1 表示未到达 归属卡 task-102 F-1）`,
            )
            .toBeGreaterThanOrEqual(1);
        if (presses < 0) {
            // 不用 test.fixme(true)：运行期调用会立刻终止本条 test，读数落盘全丢；只记注解
            testInfo.annotations.push({
                type: "fixme",
                description: "待用户确认：键盘 Tab 站点顺序里未到达 chat-input，焦点环断言未覆盖",
            });
        } else {
            // 环有 transition；等 400ms 让 box-shadow/outline 稳定后再读，否则读到过渡前的空值
            await page.waitForTimeout(400);
            const chain = await readFocusChain(page);
            focus = { presses, ...chain };
            // 链为空时 maxRingLayers 恒为 0 ⇒ 环层数断言恒绿（假绿）。
            // 先判「链里至少有一层」，再判层数上限。
            const nonEmptyLayers = chain.chain.filter((layer) => layer !== null);
            expect
                .soft(
                    nonEmptyLayers.length,
                    `${tag} ④焦点链为空（active=${String(chain.activeTid)}，层数 ${nonEmptyLayers.length}；阈值 >0 归属卡 task-102 F-2）`,
                )
                .toBeGreaterThan(0);
            // 焦点指示必须可见：要么有 alpha>0 的环层，要么有生效的 outline（style 非 none 且宽度>0）
            const hasRing = chain.chain.some((layer) => layer !== null && layer.ringLayers > 0);
            const hasOutline = chain.chain.some((layer) => {
                if (!layer) return false;
                const width = Number.parseFloat(layer.outline) || 0;
                return width > 0 && !/\bnone\b/.test(layer.outline);
            });
            expect
                .soft(
                    hasRing || hasOutline,
                    `${tag} ④焦点指示不可见（ring 层=0 且 outline 未生效）链：${chain.chain.map((l) => (l ? `${l.tid ?? l.tag}[${l.outline}]` : "null")).join(" ← ")}`,
                )
                .toBe(true);
            const ringer = chain.chain.find((layer) => layer && layer.ringLayers > 0) ?? null;
            const maxRingLayers = Math.max(
                0,
                ...chain.chain.map((layer) => layer?.ringLayers ?? 0),
            );
            expect
                .soft(
                    maxRingLayers,
                    `${tag} ④焦点环层数=${maxRingLayers}（期望≤${FOCUS_RING_MAX_LAYERS}）active=${String(chain.activeTid)} 链：${chain.chain
                        .map((layer) =>
                            layer
                                ? `${layer.tid ?? layer.tag}[border ${layer.borderTop}, ring ${layer.ringLayers}]`
                                : "null",
                        )
                        .join(" ← ")}`,
                )
                .toBeLessThanOrEqual(FOCUS_RING_MAX_LAYERS);
            expect
                .soft(
                    ringer ? ringer.borderWidthPx : 0,
                    `${tag} ④焦点环容器同时带边框（border ${ringer?.borderTop ?? "n/a"}，shadow ${ringer?.boxShadow ?? "n/a"}）`,
                )
                .toBe(0);
            // B2（doc:38 前半）：--ring 必须**等于** --primary —— 这是 DSD-1462 裁定的设计意图，不是把判据放宽。
            //    为什么「相等」才是真判据（DSD-1462 / 2026-11-11 用户裁定「统一 5 个官方 base color」）：
            //      · 官方默认 --ring = oklch(0.708 0 0)，对 --background 只有 2.58–2.63:1，低于焦点指示要求的 3:1；
            //      · 统一到 --primary 后（src 内 10 处定义全部 var(--primary)），浅色主题焦点环对比约 17:1，反而更满足可见性；
            //      · 因此判据从「两者不等」翻转成「两者相等」：有人把 --ring 改回官方灰、或只调其中一个不同步，本条立刻红。
            //    非恒真：先断言两边都非空（token 未定义 / 读不到也会红），再断言相等；阈值没有抹成`assert(true)`。
            //    后半「ring 对比 ≥3.0」归 src/styles/__tests__/tokenContrast.spec.ts（vitest），不在本 spec 判。
            const ringTokens = await page.evaluate(() => {
                const style = getComputedStyle(document.documentElement);
                const read = (name: string) => style.getPropertyValue(name).trim();
                return { ring: read("--ring"), primary: read("--primary") };
            });
            expect
                .soft(
                    ringTokens.ring,
                    `${tag} ④B2 --ring 读不到值（实测 --ring=${ringTokens.ring || "空"}，--primary=${ringTokens.primary || "空"}；DSD-1462 要求 --ring 统一为 var(--primary)，两边都必须有值）`,
                )
                .not.toBe("");
            expect
                .soft(
                    ringTokens.ring,
                    `${tag} ④B2 --ring 必须等于 --primary（DSD-1462：焦点环统一到 primary；实测 --ring=${ringTokens.ring || "空"}，--primary=${ringTokens.primary || "空"}）`,
                )
                .toBe(ringTokens.primary);
        }
    }
    return focus;
}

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
    // ① 顶带层数与顶带高度（修正口径：真机三档 3 条 / 96px，排除 settings-summary 后 2 条 / 64px、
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

    // ①带层扫描（doc:34）：必须覆盖到会话容器底边 —— **raw 段覆盖和**（含 ≤4px
    //    碎片）与 chromeHeight 之差 ≤1px。旧口径只累加 >4px 的带：1440 的导航带被 28px 行内项切成
    //    2/28/2，两侧各 2px 碎片被丢 ⇒ Σ带高 120 vs chromeHeight 124
    //    （现 chromeHeight=64），红的是量测口径不是产品缺口。
    //    碎片单列 chromeSlivers；Σ(>4px) 仅保留为诊断读数，不再参与判据。
    const chromeBandSum = layout.chromeBands.reduce((sum, band) => sum + band.h, 0);
    const bandScanGap = Math.max(0, layout.chromeHeight - layout.chromeCoverage);
    expect
        .soft(
            bandScanGap,
            `${tag} ①A2 带层扫描缺口 ${fmt(bandScanGap)}px（实测 raw 覆盖=${fmt(layout.chromeCoverage)}，chromeHeight=${fmt(layout.chromeHeight)}，≤4px 碎片 ${layout.chromeSlivers.length} 段：${describeBands(layout.chromeSlivers) || "无"}；无主（只命中裸标签、不计入覆盖）${layout.chromeUnattributed.length} 段：${describeBands(layout.chromeUnattributed) || "无"}；旧口径 Σ(>4px 带高)=${fmt(chromeBandSum)} 仅作诊断；阈值 ≤${BAND_SCAN_TOLERANCE_PX}px 归属卡 task-102 F-8/A2）实测带：${describeBands(layout.chromeBands)}`,
        )
        .toBeLessThanOrEqual(BAND_SCAN_TOLERANCE_PX);

    // ① 首带必须是常驻 chrome 带：会话页没有工作区级
    //    导航带，首带 = 容器页签行；带名集合随断点变化 ⇒ 只钉首带，不硬编码整条带名序列。
    expect
        .soft(
            layout.chromeBands[0]?.key,
            `${tag} ①首带=${String(layout.chromeBands[0]?.key)}（期望 ${FIRST_CHROME_BAND_KEY}）实测：${describeBands(layout.chromeBands)}`,
        )
        .toBe(FIRST_CHROME_BAND_KEY);

    // ① 运行态横幅只记账、不判红，但不得压缩 composer 可视高度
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
    // ② composer 块高 / 视口高（12.33%@1920×1080 / 14.80%@1440×900，绑定档是 900）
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
    //    现状 InputArea.vue:1985 的 bg-muted/30 与根 bg-background 都在（定位不稳按类名 bg-muted/30 grep）。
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

    // ③b 死区平衡（B3-②）：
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

export async function runSidebarAssertions(ctx: BaselineViewportContext): Promise<void> {
    const { page, layout, tag, testInfo } = ctx;
    // ⑥ 左栏：E1/E1a 命中区、E1' 三常驻动作、E2' new-chat 位置、E3 组头「+」、
    //    E4① 会话区头、E4② 会话/工作区次级动作常驻入口。
    //    「新建会话与搜索框纵向不重叠」不成立（该键是两项菜单触发器）。
    //    可见性一律用 count/isVisible 判（不按 rect 猜）。
    const { newChat } = layout.sidebar;
    // 让位态判据：侧栏盒宽 < 100 ⇒ rail 形态（展开态 336.39，让位态 57.03，见 NAV_YIELD_MAX_PX）。
    const navYielded = (layout.sidebarBox?.w ?? 0) < NAV_YIELD_MAX_PX;
    // sidebar-new-workspace 是**一步直达**的常驻动作
    // （点它直接开创建弹窗）；导入源改由紧邻的 sidebar-workspace-actions chevron 菜单承载。
    // 旧菜单项 sidebar-add-workspace 不得复活。菜单项未展开时不在 DOM ⇒ 展开 → 量 → 关闭。
    const trigger = page.locator('[data-testid="sidebar-new-workspace"]');
    const triggerCount = await trigger.count();
    expect
        .soft(
            triggerCount,
            `${tag} ⑥未找到 [data-testid=sidebar-new-workspace]（区头恒常动作触发器，Sidebar.vue:275）`,
        )
        .toBe(1);
    const triggerBox = triggerCount > 0 ? await trigger.first().boundingBox() : null;
    expect.soft(newChat, `${tag} ⑥未找到 [data-testid=sidebar-new-chat]`).not.toBeNull();

    // 一步直达后不再有「添加 Workspace」菜单行。
    expect
        .soft(
            await page.locator('[data-testid="sidebar-add-workspace"]').count(),
            `${tag} ⑥旧「添加 Workspace」菜单项仍在（task-1023 一步直达后应为 0）`,
        )
        .toBe(0);

    // E1 / E1a：区头动作簇 ≥32×32；导入源菜单行另按浮层口径量，断完即关。
    const menuItem = (testId: string) => page.locator(`[data-testid="${testId}"]`);
    let importSourceBox: { width: number; height: number } | null = null;
    let importSourceEnabled = false;
    const actionsTrigger = page.locator('[data-testid="sidebar-workspace-actions"]');
    if (triggerBox) {
        const triggerMin = Math.min(triggerBox.width, triggerBox.height);
        expect
            .soft(
                triggerMin,
                `${tag} ⑥E1 新建工作区命中区 ${fmt(triggerBox.width)}×${fmt(triggerBox.height)}（阈值 ≥${ACTION_CLUSTER_MIN_PX}×${ACTION_CLUSTER_MIN_PX}）`,
            )
            .toBeGreaterThanOrEqual(ACTION_CLUSTER_MIN_PX);
        const actionsBox = await actionsTrigger
            .first()
            .boundingBox()
            .catch(() => null);
        expect
            .soft(
                actionsBox ? Math.min(actionsBox.width, actionsBox.height) : 0,
                `${tag} ⑥E1 导入源菜单触发器命中区（阈值 ≥${ACTION_CLUSTER_MIN_PX}×${ACTION_CLUSTER_MIN_PX}）`,
            )
            .toBeGreaterThanOrEqual(ACTION_CLUSTER_MIN_PX);
        await actionsTrigger
            .first()
            .click({ timeout: 5000 })
            .catch(() => {});
        await menuItem("sidebar-import-source")
            .first()
            .waitFor({ state: "visible", timeout: 5000 })
            .catch(() => {});
        importSourceBox = await menuItem("sidebar-import-source")
            .first()
            .boundingBox()
            .catch(() => null);
        importSourceEnabled = await menuItem("sidebar-import-source")
            .first()
            .isEnabled()
            .catch(() => false);
        expect
            .soft(
                { importSourceBox: importSourceBox !== null },
                `${tag} ⑥E1 展开 sidebar-workspace-actions 菜单后仍取不到 sidebar-import-source（菜单内容未渲染，属空覆盖 ⇒ 必须红）`,
            )
            .toEqual({ importSourceBox: true });
        await page.keyboard.press("Escape").catch(() => {});
        await menuItem("sidebar-import-source")
            .first()
            .waitFor({ state: "detached", timeout: 5000 })
            .catch(() => {});
        const menuStillOpen = await menuItem("sidebar-import-source").count();
        expect
            .soft(
                menuStillOpen,
                `${tag} ⑥E1 区头动作菜单未关闭（实测菜单项计数 ${menuStillOpen}，阈值 0：开着的弹层会污染后续断言）`,
            )
            .toBe(0);
    }

    // ── ⑥ 判定表（类别 → 阈值 → 为什么）────────────────────────────────────────────────────────
    // 类别              | 例子                                            | 阈值
    // 常驻动作（chrome） | sidebar-new-chat / sidebar-new-workspace        | ≥28×28（E1a）；
    //                   |                                                 | 区头动作簇 ≥32×32（E1）
    // 浮层菜单行         | sidebar-import-source                           | 可见 + 可用 + 高 ≥20px + 宽 ≥120px
    // 为什么按类分开：28/32 是**常驻 chrome 的可点面积门**，防的是「图标退化成点不到」；下拉菜单行不是
    // 常驻动作，套同一阈值测的是另一件事（触摸目标尺寸），而本项目没有该 D 级口径 —— 菜单行 =
    // DropdownMenuContent（Sidebar.vue:283，class="w-56"）里的 DropdownMenuItem，shadcn/reka 默认
    // 行高 ~28px，真机实测 27.7px 属 border-box 级差。20px = 鼠标可稳定命中下限，120px 防窄条。
    // 菜单项在菜单未展开时不在 DOM（见上方展开/关闭流程），这里量的都是「真展开后」的盒子。
    // 让位态（navYielded，1440 档的既定形态）：面板被夹到 rail 宽、内容被裁掉，但**没有被销毁**，
    // 加宽窗口即原样恢复（渲染层让位，不改存储的 open）。
    // 这里钉的是「让位 ≠ 用户折叠」这条设计规则（Sidebar.vue:73-75）：
    // 让位态**不渲染** `sidebar-collapsed-strip`（那条只在用户手动折叠后出现，由 ⑥E2 判），
    // 但 `sidebar-panel` 必须仍在 DOM 里 —— 少了它，加宽窗口就恢复不回来。
    // 面板内动作（E1a / E1' / E3 / E4② / E2'）在让位态**没有对象可量**，见 NAV_YIELD_MAX_PX。
    if (navYielded) {
        const panelCount = await page.locator('[data-testid="sidebar-panel"]').count();
        const stripCount = await page.locator('[data-testid="sidebar-collapsed-strip"]').count();
        expect
            .soft(
                { panelCount, stripCount },
                `${tag} ⑥让位态 形态不符（panel=${panelCount} / 折叠条=${stripCount}；阈值 {panel:1, 折叠条:0}：D-1829 让位是渲染层夹宽、不销毁面板，且让位不是用户折叠 ⇒ 不得出现手动折叠的展开条）`,
            )
            .toEqual({ panelCount: 1, stripCount: 0 });
    }
    // 面板**展开态**才量面板内动作（让位态下它们不在 DOM，量了就是空覆盖）。
    if (!navYielded) {
        // E1a：常驻动作下限 28×28（sidebar-new-chat）
        if (newChat) {
            const newChatMin = Math.min(newChat.w, newChat.h);
            expect
                .soft(
                    newChatMin,
                    `${tag} ⑥E1a 新建会话命中区 ${fmtRect(newChat)}（实测 min=${fmt(newChatMin)}，阈值 ≥${HIT_MIN_PX}×${HIT_MIN_PX} 归属卡 task-73 E1a）`,
                )
                .toBeGreaterThanOrEqual(HIT_MIN_PX);
        }
        // E1（浮层菜单行口径，见判定表）：可见 + 可用 + 高 ≥20 + 宽 ≥120 —— **不再套** 28/32。
        // 这三项不套常驻动作的 28/32：旧写法取不到元素，等于**空覆盖**；
        // 修好展开流程后首次执行，暴露的是「27.7px < 28」这种跨类误判，故按类判定。
        // 新建工作区已是一步直达的常驻动作（上面按 32×32 量），浮层只剩导入源。
        const menuRows = [
            {
                testId: "sidebar-import-source",
                label: "导入源",
                box: importSourceBox,
                enabled: importSourceEnabled,
            },
        ];
        for (const row of menuRows) {
            const rowHeight = row.box?.height ?? 0;
            const rowWidth = row.box?.width ?? 0;
            expect
                .soft(
                    { visible: row.box !== null, enabled: row.enabled },
                    `${tag} ⑥E1 浮层菜单行 ${row.testId} 不可用（可见=${row.box !== null}，enabled=${row.enabled}；口径：浮层行须同时可见且可用）`,
                )
                .toEqual({ visible: true, enabled: true });
            expect
                .soft(
                    rowHeight,
                    `${tag} ⑥E1 浮层菜单行 ${row.testId}（${row.label}）高 ${fmt(rowHeight)}px（阈值 ≥${MENU_ROW_MIN_HEIGHT_PX}px：鼠标可稳定命中的下限；**不套**常驻动作的 ${HIT_MIN_PX}/${ACTION_CLUSTER_MIN_PX}，见判定表）`,
                )
                .toBeGreaterThanOrEqual(MENU_ROW_MIN_HEIGHT_PX);
            expect
                .soft(
                    rowWidth,
                    `${tag} ⑥E1 浮层菜单行 ${row.testId}（${row.label}）宽 ${fmt(rowWidth)}px（阈值 ≥${MENU_ROW_MIN_WIDTH_PX}px：菜单行不得退化成窄条）`,
                )
                .toBeGreaterThanOrEqual(MENU_ROW_MIN_WIDTH_PX);
        }

        // E2'：新建会话必须在首个会话行之上（Sidebar.vue:373-413 现状仍在搜索行 ⇒ 改前必红）
        //      判据/采样口径加固，红值来源与取样口径见 readNewChatAnchor 注释。
        //      A 判据（底边 − 顶边 ≤ 0）**不得单独使用** —— 只挪数字就能骗过它；必须与
        //      B（new-chat 底边 ≤ 列表容器顶边）和 C（首行落在容器可视区内）在同一帧、同一
        //      scrollTop 状态下同时成立。「0 条会话时 boundingBox 无限等待」
        //      由 querySelector 返回 null 天然规避（不再需要先 count）。
        const anchor = await readNewChatAnchor(page);
        testInfo.annotations.push({
            type: "newchat-anchor",
            description: `${tag} scrollTop ${fmt(anchor.scrollTopBefore)}→${fmt(anchor.scrollTop)} 容器 ${fmtRect(anchor.container)} newChat ${fmtRect(anchor.newChat)} firstRow ${fmtRect(anchor.firstRow)} frames=${anchor.frames} stable=${anchor.stable}`,
        });
        console.log(
            `[task-174] ${tag} ⑥E2' 锚点 container=${fmtRect(anchor.container)} newChat=${fmtRect(anchor.newChat)} firstRow=${fmtRect(anchor.firstRow)} scrollTop ${fmt(anchor.scrollTopBefore)}→${fmt(anchor.scrollTop)} frames=${anchor.frames} stable=${anchor.stable}`,
        );
        if (anchor.newChat && anchor.firstRow && anchor.container) {
            const newChatBottom = anchor.newChat.y + anchor.newChat.h;
            const containerTop = anchor.container.y;
            const containerBottom = containerTop + anchor.container.h;
            const firstRowBottom = anchor.firstRow.y + anchor.firstRow.h;
            const anchorMsg = `容器 ${fmtRect(anchor.container)}｜newChat ${fmtRect(anchor.newChat)}｜firstRow ${fmtRect(anchor.firstRow)}｜scrollTop ${fmt(anchor.scrollTopBefore)}→${fmt(anchor.scrollTop)}（容器=${'[data-testid="sidebar-workspace-groups"]'}）`;
            // A（原判据，保留但不单独使用）：new-chat 底边不得低于首个会话行顶边。
            expect
                .soft(
                    newChatBottom - anchor.firstRow.y,
                    `${tag} ⑥E2' A 新建会话底边 ${fmt(newChatBottom)} 未高于首个会话行顶边 ${fmt(anchor.firstRow.y)}（差值 ${fmt(newChatBottom - anchor.firstRow.y)}px，阈值 ≤0 归属卡 task-13 E2'）｜${anchorMsg}`,
                )
                .toBeLessThanOrEqual(0);
            // B（新增·结构性）：new-chat 行必须在列表容器**之上**，不能浮在列表内部。
            expect
                .soft(
                    newChatBottom - containerTop,
                    `${tag} ⑥E2' B 新建会话底边 ${fmt(newChatBottom)} 未落在列表容器顶边 ${fmt(containerTop)} 之上（差值 ${fmt(newChatBottom - containerTop)}px，阈值 ≤0 归属卡 task-13 E2'）｜${anchorMsg}`,
                )
                .toBeLessThanOrEqual(0);
            // C（新增·杀掉采样假象）：首行必须落在容器可视区内 —— 滚出容器的元素即使 y 更小也不算数。
            expect
                .soft(
                    anchor.firstRow.y - containerTop,
                    `${tag} ⑥E2' C 首个会话行顶边 ${fmt(anchor.firstRow.y)} 在列表容器顶边 ${fmt(containerTop)} 之上（越界 ${fmt(anchor.firstRow.y - containerTop)}px，阈值 ≥-0.5：首行必须落在容器可视区内，滚出容器的元素不算读数 归属卡 task-13 E2'）｜${anchorMsg}`,
                )
                .toBeGreaterThanOrEqual(-0.5);
            expect
                .soft(
                    firstRowBottom - containerBottom,
                    `${tag} ⑥E2' C 首个会话行底边 ${fmt(firstRowBottom)} 越出列表容器底边 ${fmt(containerBottom)}（越界 ${fmt(firstRowBottom - containerBottom)}px，阈值 ≤0.5 归属卡 task-13 E2'）｜${anchorMsg}`,
                )
                .toBeLessThanOrEqual(0.5);
            // 归零必须真的生效：读取时容器仍被滚走 ⇒ 上面的 rect 不可信（读数本身不作数）。
            expect
                .soft(
                    anchor.scrollTop,
                    `${tag} ⑥E2' 取样时列表容器 scrollTop ${fmt(anchor.scrollTop)} ≠ 0（归零未生效或取样期间被重新滚走，读数不可信 归属卡 task-13 E2'）｜${anchorMsg}`,
                )
                .toBe(0);
        } else {
            expect
                .soft(
                    {
                        container: anchor.container,
                        newChat: anchor.newChat,
                        firstRow: anchor.firstRow,
                        scrollTop: anchor.scrollTop,
                        stable: anchor.stable,
                    },
                    `${tag} ⑥E2' 同帧取样取不到列表容器 / 新建会话 / 首个会话行（不 skip，按 fail 暴露 归属卡 task-13 E2'；frames=${anchor.frames} stable=${anchor.stable}）`,
                )
                .toBeNull();
        }

        // E3 / E4① / E4②：常驻可见性用 count + isVisible 判据
        // `sidebar-group-add` 在 packages/ui/src 全仓 0 命中（git log -S 只命中 spec 提交
        // 153e83cdf）⇒ 旧写法是**空覆盖**：产品把「组头新建会话」实现在工作区分组
        // （WorkspaceSessionGroups.vue:484 `sidebar-workspace-group-new-<wsid>`，min-h-7 min-w-7 常驻）
        // 与独立会话区（:403 `sidebar-standalone-group-new`）上。判据仍是不 hover 也可见，未放宽。
        const groupAdd = page.locator(
            '[data-testid^="sidebar-workspace-group-new-"], [data-testid="sidebar-standalone-group-new"]',
        );
        const groupAddCount = await groupAdd.count();
        const groupAddVisible = groupAddCount > 0 ? await groupAdd.first().isVisible() : false;
        expect
            .soft(
                groupAddVisible,
                `${tag} ⑥E3 会话组头「+」不 hover 即不可见（实测 count=${groupAddCount} visible=${groupAddVisible}，阈值 可见=true 归属卡 task-73 E3）`,
            )
            .toBe(true);
        const sessionsHeaderCount = await page
            .locator('[data-testid="sidebar-sessions-header"]')
            .count();
        expect
            .soft(
                sessionsHeaderCount,
                `${tag} ⑥E4① 会话区头计数 ${sessionsHeaderCount}（实测 ${sessionsHeaderCount}，阈值 =1 归属卡 task-73 E4①）`,
            )
            .toBe(1);
        // ⑥E4① 读数一致性（口径①）：区头计数 = 列表**实际渲染**的会话行数，
        // 空态 0。上面那条只判「区头存在且唯一」，判不出「数字是不是真的」—— 数字写死 0 或
        // 只数当前工作区都能过。取样口径同 readNewChatAnchor（同帧、scrollTop 归零）。
        const counts = await readSessionsCount(page);
        testInfo.annotations.push({
            type: "sessions-count",
            description: `${tag} ⑥E4① 区头文本 "${counts.countText ?? "n/a"}" 解析 ${counts.countParsed ?? "n/a"} / 渲染行 ${counts.rows} ｜ container=${counts.containerPresent} scrollTop=${fmt(counts.scrollTop)} frames=${counts.frames} stable=${counts.stable}`,
        });
        console.log(
            `[task-52] ${tag} ⑥E4① 区头计数文本="${counts.countText ?? "n/a"}" 解析=${counts.countParsed ?? "n/a"} 渲染行=${counts.rows} container=${counts.containerPresent} scrollTop=${fmt(counts.scrollTop)} frames=${counts.frames} stable=${counts.stable}`,
        );
        expect
            .soft(
                counts.countParsed,
                `${tag} ⑥E4① 区头计数不是可解析的整数（原始文本="${counts.countText ?? "n/a"}"；计数必须是独立渲染的数字节点 归属卡 task-52 / DSD-1464 口径①）`,
            )
            .not.toBeNull();
        expect
            .soft(
                counts.countParsed,
                `${tag} ⑥E4① 区头计数 ${counts.countParsed ?? "n/a"} ≠ 列表实际渲染的会话行数 ${counts.rows}（口径 = 独立会话区 + 各已展开工作区分组的可见会话合计，空态写 0；归属卡 task-52 / DSD-1464 口径①）`,
            )
            .toBe(counts.rows);
        // 空态必须写 0（而不是留空 / 写「暂无」）：计数节点恒在，0 也得是数字。
        if (counts.rows === 0) {
            expect
                .soft(
                    counts.countText,
                    `${tag} ⑥E4① 空态计数文本应为 "0"（实测 "${counts.countText ?? "n/a"}"；归属卡 task-52 / DSD-1464 口径①）`,
                )
                .toBe("0");
        }
        // 取样可信度：区头与计数节点都必须真的在 DOM 里（容器缺失时 rows 恒 0，会假绿）。
        expect
            .soft(
                counts.containerPresent,
                `${tag} ⑥E4① 取不到 [data-testid="sidebar-workspace-groups"] 容器 ⇒ 行数读 0 不可信（归属卡 task-52 / DSD-1464 口径①）`,
            )
            .toBe(true);
        // 同一处空覆盖 —— 会话行「⋯」的真键是 SessionItem.vue:174 `session-item-more`
        // （h-7 w-7，opacity-70 常驻，hover 才 100），`sidebar-session-more` 产品从未有过。
        const sessionMoreVisible = await page
            .locator('[data-testid="session-item-more"]')
            .first()
            .isVisible()
            .catch(() => false);
        expect
            .soft(
                sessionMoreVisible,
                `${tag} ⑥E4② 会话次级动作 session-item-more 不常驻（实测 visible=${sessionMoreVisible}，阈值 true 归属卡 task-73 E4②）`,
            )
            .toBe(true);
        // 工作区行「⋯」真键带工作区 id：WorkspaceSessionGroups.vue:501 `sidebar-workspace-more-<wsid>`
        // （h-7 w-7，opacity-70 常驻），无 id 的 `sidebar-workspace-more` 不存在。
        const workspaceMoreVisible = await page
            .locator('[data-testid^="sidebar-workspace-more-"]')
            .first()
            .isVisible()
            .catch(() => false);
        expect
            .soft(
                workspaceMoreVisible,
                `${tag} ⑥E4② 工作区次级动作 sidebar-workspace-more-<wsid> 不常驻（实测 visible=${workspaceMoreVisible}，阈值 true 归属卡 task-73 E4②）`,
            )
            .toBe(true);

        // E1'：常驻动作（add-workspace / session-search）默认可见。
        // 左栏「工作区设置/成员」第二入口已删除（「不再渲染」由单测
        // `Sidebar.spec.ts` 的负向用例守住，e2e 侧不留该入口的 testid 字面）⇒ 设置/成员改由
        // 工作区页导航承载，可达性在同屏路由块里验（`workspace-nav-settings` / `-members`）。
        const sessionSearchVisible = await page
            .locator('[data-testid="sidebar-session-search"]')
            .first()
            .isVisible()
            .catch(() => false);
        expect
            .soft(
                sessionSearchVisible,
                `${tag} ⑥E1' 会话检索入口不常驻（实测 visible=${sessionSearchVisible}，阈值 true 归属卡 task-73 E1'）`,
            )
            .toBe(true);
    }

    // E2：rail（折叠）态仍要有检索入口（现状 rail 只剩 28×28 展开按钮 ⇒ 改前必红）。
    //     这一步会改左栏形态，所以放在 ⑥ 最末，并在末尾点展开按钮复原。
    const collapseBtn = page.locator('[data-testid="sidebar-collapse"]');
    const collapseHit = await collapseBtn.count();
    if (collapseHit > 0)
        await collapseBtn
            .first()
            .click({ timeout: 5000 })
            .catch(() => {});
    const railReached = (await page.locator('[data-testid="sidebar-collapsed-strip"]').count()) > 0;
    expect
        .soft(
            railReached,
            `${tag} ⑥E2 左栏未进入 rail 折叠态（collapse 命中 ${collapseHit}，sidebar-collapsed-strip 未出现）⇒ 检索断言无法验证（不 skip，按 fail 暴露 归属卡 task-73 E2）`,
        )
        .toBe(true);
    if (railReached) {
        const railSearchCount = await page
            .locator('[data-testid="sidebar-session-search"]')
            .count();
        expect
            .soft(
                railSearchCount,
                `${tag} ⑥E2 rail 态检索入口命中 ${railSearchCount} 个（实测 ${railSearchCount}，阈值 ≥1；rail 内只剩展开按钮 = 缺陷 归属卡 task-73 E2）`,
            )
            .toBeGreaterThanOrEqual(1);
        const expandVisible = await page
            .locator('[data-testid="sidebar-expand"]')
            .first()
            .isVisible()
            .catch(() => false);
        expect
            .soft(
                expandVisible,
                `${tag} ⑥E2 rail 态展开按钮不可见（实测 visible=${expandVisible}，阈值 true 归属卡 task-73 E2）`,
            )
            .toBe(true);
        await page
            .locator('[data-testid="sidebar-expand"]')
            .first()
            .click({ timeout: 5000 })
            .catch(() => {});
    }
}

export async function runWorkspaceRouteAssertions(ctx: BaselineViewportContext): Promise<void> {
    const { page, tag } = ctx;
    // ⑥E1'（路由可达性）：只在 1920 屏、且**截图之后**做 —— page.goto 会毁掉页面状态，
    // 放在截图前会把 1920 基线图拍成设置页。只验 router 已注册的两条目标路由能打开。
    const wsMatch = /\/workbench\/([^/?#]+)/.exec(page.url());
    const wsId = wsMatch?.[1] ?? null;
    if (!wsId) return;

    const settingsPath = `/workbench/${wsId}/settings?tab=config`;
    await page.goto(settingsPath, { waitUntil: "load" });
    expect
        .soft(
            page.url(),
            `${tag} ⑥E1' 配置工作区页不可达（实测 ${page.url()}，期望含 ${settingsPath} 归属卡 task-73 E1'）`,
        )
        .toContain(`/workbench/${wsId}/settings`);
    // 设置/成员只从**工作区页导航**进入 ⇒ 导航项必须在场。
    // 口径：整页 goto 后壳层要等工作区 hydrate 才挂导航，故用有界 waitFor（非即时 isVisible），
    // 与文件内其它「短步探针」同型；超时仍按 false 记账，不改变失败语义。
    const settingsNavVisible = await page
        .locator('[data-testid="workspace-nav-settings"]')
        .first()
        .waitFor({ state: "visible", timeout: 8000 })
        .then(() => true)
        .catch(() => false);
    expect
        .soft(
            settingsNavVisible,
            `${tag} ⑥E1' 工作区页导航缺「设置」项（实测 visible=${settingsNavVisible}；task-150 起设置页只能从工作区页导航进入）`,
        )
        .toBe(true);
    const membersPath = `/workbench/${wsId}/members`;
    await page.goto(membersPath, { waitUntil: "load" });
    expect
        .soft(
            page.url(),
            `${tag} ⑥E1' 成员页不可达（实测 ${page.url()}，期望含 ${membersPath} 归属卡 task-73 E1'）`,
        )
        .toContain(`/workbench/${wsId}/members`);
    const membersNavVisible = await page
        .locator('[data-testid="workspace-nav-members"]')
        .first()
        .waitFor({ state: "visible", timeout: 8000 })
        .then(() => true)
        .catch(() => false);
    expect
        .soft(
            membersNavVisible,
            `${tag} ⑥E1' 工作区页导航缺「成员」项（实测 visible=${membersNavVisible}；task-150 起成员页只能从工作区页导航进入）`,
        )
        .toBe(true);
    // 工作区配置入口从导航面板区头删除后不得再常驻。
    // 断言锚点就是下一句的开头。
    const configEntryCount = await page
        .locator('[data-testid^="sidebar-workspace-config"]')
        .count();
    expect
        .soft(
            configEntryCount,
            `${tag} ⑥E1' 工作区配置入口不常驻（实测 ${configEntryCount}，期望 0；DSD-1515 已删 sidebar-workspace-config，归属卡 task-150 / task-176）`,
        )
        .toBe(0);
}
