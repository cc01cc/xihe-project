import { expect } from "@playwright/test";
import {
    CHROME_MAX_CONTENT_TOP,
    DOCK_TOGGLE_LEGACY_TESTID,
    DOCK_TOGGLE_TESTID,
    HIT_MIN_PX,
    RETIRED_PANEL_ICON_SELECTOR,
    fmt,
    type BaselineViewportContext,
    type DockReading,
} from "./contracts";

export async function runDockAssertions(ctx: BaselineViewportContext): Promise<DockReading> {
    const { page, layout, tag } = ctx;
    // ⑤ 右栏折叠态的开合控件（D1 修正沿革：当时以为缺的是**单一 toggle**，逐面板开合图标簇曾是
    //    独立组件；该图标簇随 task-137 / D-1907 整体退场（组件本体一并删除）—— 面板开合
    //    只剩右栏容器 WorkspaceDock.vue 的页签行与 `workspace-dock-toggle`（WorkspaceWorkbench.vue:1241
    //    渲染），本段判据即按这两处判。D2：折叠后整列含页签行不渲染、无展开把手 ⇒ dock-open 命中 0）
    // D-1907 rev5 判据（取代 rev3 的「唯一 + 可见 + 可开」三项，rev4 更正 rail 内只剩 28px 展开按钮）：
    // 折叠态 ⇒ 开合图标唯一、可见、可点开，且**必须位于顶栏右侧常驻区、不得落在右栏 DOM 子树内**；
    // 展开态 ⇒ 顶部六面板图标退场，且点已激活页签不关整列。
    // ⑤ 右栏单一开合图标（D1/D2/D4；D-1907 rev3 B + rev5 位置口径；task-102 二轮：
    //    F-3 展开态也要判位置、F-4 不再用「页面上任意 aria-pressed」判展开、
    //    F5'/F-7 六面板图标改**计数**判据（不按 rect 猜可见性）、D1 判 aria-pressed 翻转。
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
    // D2：不得出现 rail 竖条（D-1907 rev3 已作废「折叠态留 40±2px 把手」）
    expect
        .soft(
            railCount,
            `${tag} ⑤D2 出现 dock-rail 竖条 ${railCount} 个（实测 ${railCount}，阈值 0 归属卡 task-73 D2）`,
        )
        .toBe(0);
    // rev5 / F-3：图标必须在顶栏常驻区、不得落在右栏 DOM 子树内 —— 折叠与展开两态同判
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
        // D1：点击必须翻转 aria-pressed（与 F-1 同型 —— 不翻转等于没有开关）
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
        // F5'/F-7（task-9 改判据）：展开态顶部不得再有六颗桌面面板图标 —— 数六个**精确 id**（D-1907 后全仓退役 ⇒ 期望 0），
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
        // task-24（D-1907）：墓碑门（数已退役 id = 0）天然趋于恒真 —— id 删干净后就永远为 0，
        // 挡不住「换一套新图标簇回来」。故配一条**正向**锚点：展开态唯一开合入口
        // [data-testid=workspace-dock-toggle] 恰好 1 个且 aria-pressed="true"（= 右栏当前展开；
        // 控件由 WorkspaceWorkbench.vue:1241 渲染，:aria-pressed="dockOpen"）。
        // 与 task-137 mock 侧「唯一开合入口 = 1」同口径：入口被复制成两个、被换成第二套面板图标簇、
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
