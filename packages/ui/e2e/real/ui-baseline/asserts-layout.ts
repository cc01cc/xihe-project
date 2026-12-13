/**
 * UI 基线断言的 dock / focus / 版式门与 chrome 判据。
 *
 * <p>由 `asserts.ts` 拆分而来。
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
    BAND_SCAN_TOLERANCE_PX,
    CHROME_MAX_BANDS,
    CHROME_ROW_HEIGHT_PX,
    FIRST_CHROME_BAND_KEY,
    fmtRect,
    describeBands,
    type BaselineViewportContext,
    type DockReading,
    type FocusReading,
} from "./contracts";
import { readFocusChain, tabToChatInput } from "./readers";
/**
 * UI 基线断言集（dock / focus / layout / sidebar / workspace-route 五个断言组，合一个模块）。
 */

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
