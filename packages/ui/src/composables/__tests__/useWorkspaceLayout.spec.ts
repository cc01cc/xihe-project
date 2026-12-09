import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { effectScope, nextTick, ref } from "vue";
import { useGlobalRailState } from "../../components/sidebar/globalRailState";
import {
    DOCK_MAX_TABS,
    DOCK_TAB_IDS,
    DOCK_WIDTH_DEFAULT,
    DOCK_WIDTH_MAX,
    DOCK_WIDTH_MIN,
    MAIN_COMFORT_MIN_WIDTH,
    MAIN_MIN_WIDTH,
    MOBILE_DRAWER_MIN_WIDTH,
    NAV_WIDTH_DEFAULT,
    NAV_WIDTH_MAX,
    NAV_WIDTH_MIN,
    RAIL_WIDTH,
    TREE_WIDTH_DEFAULT,
    TREE_WIDTH_MAX,
    TREE_WIDTH_MIN,
    canOpenDockTab,
    canOpenPaneTab,
    clampDockWidth,
    clampNavWidth,
    clampNavWidthForViewport,
    clampTreeWidth,
    computeWorkbenchSqueeze,
    defaultGlobalLayout,
    defaultWorkspaceLayout,
    defaultWorkspaceLayoutForViewport,
    isDockTabId,
    mobileDrawerWidth,
    useWorkspaceLayout,
} from "../useWorkspaceLayout";

beforeEach(() => {
    localStorage.clear();
    vi.clearAllMocks();
    vi.stubGlobal(
        "fetch",
        vi.fn<typeof fetch>(() => Promise.reject(new Error("offline"))),
    );
});

afterEach(() => {
    vi.unstubAllGlobals();
});

describe("global layout defaults and CP fallback (task-1867)", () => {
    it("defaults to the fixed icon rail and the default panel width", () => {
        expect(RAIL_WIDTH).toBe(56);
        expect(defaultGlobalLayout()).toEqual({ navWidth: NAV_WIDTH_DEFAULT });
    });

    it("clamps the panel width into the 220-360 range", () => {
        expect(clampNavWidth(100)).toBe(NAV_WIDTH_MIN);
        expect(clampNavWidth(900)).toBe(NAV_WIDTH_MAX);
        expect(clampNavWidth(Number.NaN)).toBe(NAV_WIDTH_DEFAULT);
        expect(clampNavWidth(281.6)).toBe(282);
    });

    it("keeps the retired global key untouched and uses the CP-backed value", () => {
        localStorage.setItem("xihe-layout-global", JSON.stringify({ navWidth: 900 }));
        const layout = useWorkspaceLayout({
            isMobile: ref(false),
            globalLayout: {
                values: ref({ navWidth: 300 }),
                revision: ref(2),
                preview: vi.fn<(patch: unknown) => void>(),
                saveNow: vi.fn<() => Promise<void>>(() => Promise.resolve()),
            } as never,
        });

        expect(layout.navWidth.value).toBe(300);
        expect(localStorage.getItem("xihe-layout-global")).toBe(JSON.stringify({ navWidth: 900 }));
    });

    it("falls back to the in-memory default when the CP layout read fails", async () => {
        const { useUserLayoutState } = await import("../useUserLayout");
        const state = useUserLayoutState({ scope: () => ({ kind: "global" }) });
        await state.reload();

        expect(state.ready.value).toBe(true);
        expect(state.values.value?.navWidth).toBeNull();
        expect(localStorage.getItem("xihe-layout-global")).toBeNull();
    });
});

describe("per-workspace dock layout defaults (task-1867)", () => {
    it("defaults to a collapsed dock with no tabs and the 360px default width", () => {
        expect(defaultWorkspaceLayout()).toEqual({
            treeCollapsed: false,
            treeWidth: TREE_WIDTH_DEFAULT,
            dockCollapsed: true,
            dockWidth: DOCK_WIDTH_DEFAULT,
            dockTabs: [],
            activeDockTab: null,
            // task-138：按容器的活动页签默认是空的（读侧才把旧 activeDockTab 归一到 right）。
            activeDockTabs: { main: null, right: null },
            // task-94 S1：floating 退场后的**存储默认**是 pinned（旧键里的 "floating" 仍能读，
            // 但渲染侧已没有产生它的路径）；这里跟着改成 pinned，别把 impl 的默认当 bug 改回去。
            dockMode: "pinned",
            dockFocus: false,
            // C3: pages never enter the tab bar; the default open set is empty.
            openTabs: [],
            // D-1545：窄屏当前显示的栏（旧载荷缺字段 ⇒ 读成 main，行为同改动前）。
            activeColumn: "main",
            // task-65 A 段（D-1777/D-1778）：文件内容投到哪个容器的唯一真源，默认右栏
            // （今天唯一已接线的挂载点）。旧载荷缺字段 ⇒ 读成默认，不新增持久化键。
            openTarget: "right",
        });
    });

    it("clamps the dock width into the 320-480 range", () => {
        expect(clampDockWidth(100)).toBe(DOCK_WIDTH_MIN);
        expect(clampDockWidth(9999)).toBe(DOCK_WIDTH_MAX);
        expect(clampDockWidth(Number.NaN)).toBe(DOCK_WIDTH_DEFAULT);
        expect(clampDockWidth(359.4)).toBe(359);
    });

    it("leaves the retired workspace browser key untouched", () => {
        const raw = JSON.stringify({ treeWidth: 300, dockWidth: 420 });
        localStorage.setItem("xihe-layout-ws:ws-1", raw);
        expect(localStorage.getItem("xihe-layout-ws:ws-1")).toBe(raw);
        expect(defaultWorkspaceLayout().treeWidth).toBe(TREE_WIDTH_DEFAULT);
    });

    it("refuses the next dock tab once DOCK_MAX_TABS is reached (D26-06)", () => {
        // Only known ids are allowed, so the cap is exercised through the pure predicate.
        expect(canOpenDockTab(0)).toBe(true);
        expect(canOpenDockTab(DOCK_MAX_TABS - 1)).toBe(true);
        expect(canOpenDockTab(DOCK_MAX_TABS)).toBe(false);
        expect(canOpenDockTab(DOCK_MAX_TABS + 1)).toBe(false);
        // A corrupt count cannot describe an open set: fail open, like the other readers.
        expect(canOpenDockTab(Number.NaN)).toBe(true);
    });
});

describe("useWorkspaceLayout", () => {
    it("derives the main offset and keeps CP previews to the non-mobile shell", async () => {
        const scope = effectScope();
        useGlobalRailState().value.open = true;
        const globalLayout = {
            values: ref({ navWidth: NAV_WIDTH_DEFAULT }),
            revision: ref(2),
            preview: vi.fn<(patch: unknown) => void>(),
            saveNow: vi.fn<() => Promise<void>>(() => Promise.resolve()),
        };
        const layout = scope.run(() =>
            useWorkspaceLayout({ isMobile: ref(false), globalLayout: globalLayout as never }),
        )!;

        expect(layout.railWidth.value).toBe(RAIL_WIDTH);
        // S3a audit P1-3: the offset must use the *rendered* (breakpoint-clamped)
        // width, otherwise a window narrowed after a wide drag leaves a gap.
        expect(layout.effectiveNavWidth.value).toBe(
            clampNavWidthForViewport(NAV_WIDTH_DEFAULT, window.innerWidth),
        );
        expect(layout.mainOffset.value).toBe(
            RAIL_WIDTH + clampNavWidthForViewport(NAV_WIDTH_DEFAULT, window.innerWidth),
        );

        layout.setNavWidth(320);
        await nextTick();

        expect(layout.mainOffset.value).toBe(
            RAIL_WIDTH + clampNavWidthForViewport(320, window.innerWidth),
        );
        expect(globalLayout.preview).toHaveBeenCalledWith(
            expect.objectContaining({ expectedRevision: 2, navWidth: 320 }),
        );

        layout.toggleNav();
        await nextTick();

        // R-D: the rail offset survives a collapsed panel (it no longer becomes 0).
        expect(layout.mainOffset.value).toBe(RAIL_WIDTH);

        layout.nudgeNavWidth(1000);
        expect(layout.navWidth.value).toBe(NAV_WIDTH_MAX);
        layout.resetNavWidth();
        expect(layout.navWidth.value).toBe(NAV_WIDTH_DEFAULT);

        scope.stop();
    });

    it("starts collapsed on mobile without previewing a desktop preference", async () => {
        const isMobile = ref(true);
        const scope = effectScope();
        const globalLayout = {
            values: ref({ navWidth: 300 }),
            revision: ref(1),
            preview: vi.fn<(patch: unknown) => void>(),
            saveNow: vi.fn<() => Promise<void>>(() => Promise.resolve()),
        };
        const layout = scope.run(() =>
            useWorkspaceLayout({ isMobile, globalLayout: globalLayout as never }),
        )!;

        // The mobile sheet starts closed and owns no desktop layout preference.
        expect(layout.navOpen.value).toBe(false);
        expect(layout.railWidth.value).toBe(RAIL_WIDTH);
        expect(layout.mainOffset.value).toBe(0);

        layout.toggleNav();
        await nextTick();
        expect(globalLayout.preview).not.toHaveBeenCalled();

        isMobile.value = false;
        layout.setNavWidth(340);
        await nextTick();

        expect(globalLayout.preview).toHaveBeenCalledWith(
            expect.objectContaining({ expectedRevision: 1, navWidth: 340 }),
        );

        scope.stop();
    });
});

describe("PLAN-0582 S3a: breakpoint helpers (S2 audit P1-1/P1-4)", () => {
    it("clamps the navigation panel per breakpoint without rewriting the stored value", () => {
        expect(clampNavWidthForViewport(280, 1920)).toBe(280);
        expect(clampNavWidthForViewport(280, 1440)).toBe(280);
        expect(clampNavWidthForViewport(280, 1439)).toBe(260);
        expect(clampNavWidthForViewport(360, 1280)).toBe(260);
        expect(clampNavWidthForViewport(360, 1024)).toBe(240);
        // The user value survives: the clamp is render-only.
        expect(clampNavWidthForViewport(220, 1024)).toBe(220);
    });

    it("seeds the files+monitor dock default at both breakpoints, opening it only on wide screens", () => {
        /**
         * 为什么宽屏首启带 `files` 是【期望行为】而不是副作用（card task-139/157 的问题）：
         * `task-94 S5 / D4`（Lead 2026-11-17 裁「D4 必须同批修」）明写**两档首启都带 files 页签**，
         * 与 `task-65 A 段`（`D-1777`/`D-1778`，「右侧容器显示目录树组件」）同源。
         * 反面实证就在 D4 里：<1800 首启若不给 files 页签，`renderedDockTabs=0`、树根本不在 DOM ⇒
         * 用户会以为「树不在这个版本里」。少一个页签不是布局差异，是**功能看起来不存在**。
         * ⇒ 两档唯一差异是「dock 是否已展开」：宽屏展开且 files 在前，窄屏收起但页签与激活项就位。
         */
        const wide = defaultWorkspaceLayoutForViewport(1920);
        expect(wide.dockCollapsed).toBe(false);
        expect(wide.dockTabs).toEqual(["files", "monitor"]);
        expect(wide.activeDockTab).toBe("files");

        const narrow = defaultWorkspaceLayoutForViewport(1440);
        expect(narrow.dockCollapsed).toBe(true);
        expect(narrow.dockTabs).toEqual(["files", "monitor"]);
        expect(narrow.activeDockTab).toBe("files");
    });
});

describe("PLAN-0582 S3b: draggable columns, dock mode and anti-squeeze", () => {
    it("clamps the file tree width to 200-320", () => {
        expect(clampTreeWidth(TREE_WIDTH_DEFAULT)).toBe(240);
        expect(clampTreeWidth(120)).toBe(TREE_WIDTH_MIN);
        expect(clampTreeWidth(999)).toBe(TREE_WIDTH_MAX);
        expect(clampTreeWidth(Number.NaN)).toBe(TREE_WIDTH_DEFAULT);
        expect(clampTreeWidth(287.4)).toBe(287);
    });

    it("pins the dock mode at every viewport", () => {
        for (const viewport of [2560, 1920, 1800, 1799, 1440, 1280, 1024, 768, 0, Number.NaN]) {
            expect(defaultWorkspaceLayoutForViewport(viewport).dockMode).toBe("pinned");
        }
    });

    it("computes the two-column main width from the dock alone (no tree term, task-94 S2)", () => {
        expect(
            computeWorkbenchSqueeze({ workbenchWidth: 1804, dockWidth: 360, dockOpen: true }),
        ).toEqual({ mainWidth: 1444, navYielded: false });
        expect(
            computeWorkbenchSqueeze({ workbenchWidth: 1804, dockWidth: 360, dockOpen: false }),
        ).toEqual({ mainWidth: 1804, navYielded: false });
    });

    it("yields the navigation panel at the comfort floor", () => {
        const squeezed = computeWorkbenchSqueeze({
            workbenchWidth: 1000,
            navPanelWidth: 240,
            dockWidth: 360,
            dockOpen: true,
        });
        expect(squeezed.navYielded).toBe(true);
        expect(squeezed.mainWidth).toBe(880);
        expect(squeezed.mainWidth).toBeGreaterThanOrEqual(MAIN_COMFORT_MIN_WIDTH);
    });

    it("lets the main column break the 640 floor instead of switching shape (D-1829)", () => {
        const squeezed = computeWorkbenchSqueeze({
            workbenchWidth: 900,
            navPanelWidth: 0,
            dockWidth: 360,
            dockOpen: true,
        });
        expect(squeezed.mainWidth).toBe(540);
        expect(squeezed.mainWidth).toBeLessThan(MAIN_MIN_WIDTH);
        expect(
            computeWorkbenchSqueeze({
                workbenchWidth: 900,
                navPanelWidth: 0,
                dockWidth: 360,
                dockOpen: false,
            }).mainWidth,
        ).toBe(900);
    });

    it("uses 640 as the report line only (no second magic number, D-1829)", () => {
        const onTheLine = computeWorkbenchSqueeze({
            workbenchWidth: 1000,
            dockWidth: 360,
            dockOpen: true,
        });
        expect(onTheLine.mainWidth).toBe(MAIN_MIN_WIDTH);
        const below = computeWorkbenchSqueeze({
            workbenchWidth: 999,
            dockWidth: 360,
            dockOpen: true,
        });
        expect(below.mainWidth).toBe(MAIN_MIN_WIDTH - 1);
    });

    it("never yields the dock itself: the row gives way in the order nav to broken floor", () => {
        const narrow = computeWorkbenchSqueeze({
            workbenchWidth: 800,
            navPanelWidth: 240,
            dockWidth: 360,
            dockOpen: true,
        });
        expect(narrow.navYielded).toBe(true);
        expect(narrow.mainWidth).toBe(680);
        expect(narrow.mainWidth).toBeGreaterThanOrEqual(MAIN_MIN_WIDTH);
    });
});

describe("PLAN-0582 S5-W2: navigation panel yields (spec 1.5-C rule 2)", () => {
    const navPanelWidth = (viewport) => (viewport < 1280 ? 240 : viewport < 1440 ? 260 : 280);
    const workbenchWidth = (viewport) => viewport - RAIL_WIDTH - navPanelWidth(viewport);

    it("yields the navigation panel so the 640 floor becomes reachable", () => {
        const viewport = 1100;
        const result = computeWorkbenchSqueeze({
            workbenchWidth: workbenchWidth(viewport),
            navPanelWidth: navPanelWidth(viewport),
            dockWidth: 360,
            dockOpen: true,
        });
        expect(result.navYielded).toBe(true);
        expect(result.mainWidth).toBe(804 - 360 + 240);
        expect(result.mainWidth).toBeGreaterThanOrEqual(MAIN_MIN_WIDTH);
    });

    it("keeps 1024px two-column with a broken floor now that the tree no longer pads the row (D-1829)", () => {
        const viewport = 1024;
        const result = computeWorkbenchSqueeze({
            workbenchWidth: workbenchWidth(viewport),
            navPanelWidth: navPanelWidth(viewport),
            dockWidth: 360,
            dockOpen: true,
        });
        expect(result.navYielded).toBe(true);
        expect(result.mainWidth).toBe(608);
        expect(result.mainWidth).toBeLessThan(MAIN_MIN_WIDTH);
    });
});

// task-6（DSD-1453 / N-6 选 A）：静态 context 页签已退役 —— 会话信息只经右栏
// `pane:<container>:session-config:<sid>` 页签（本体仍是同一份 SessionContextPanel）。
describe("task-6：静态 context 页签退役", () => {
    it("no longer treats context as a dock tab id", () => {
        expect(DOCK_TAB_IDS).not.toContain("context");
        expect(isDockTabId("context")).toBe(false);
        // task-2183：右栏新增 `audit` 一项；既有 7 项顺序未动（顺序判据在下方逐项钉住）。
        expect(DOCK_TAB_IDS).toHaveLength(8);
        expect(isDockTabId("approval")).toBe(false);
    });

    it("knows the delegation tab id (PLAN-0659 T1.4)", () => {
        expect(DOCK_TAB_IDS).toContain("delegation");
        expect(isDockTabId("delegation")).toBe(true);
        expect(new Set(DOCK_TAB_IDS).size).toBe(DOCK_TAB_IDS.length);
        expect(DOCK_MAX_TABS).toBeLessThanOrEqual(DOCK_TAB_IDS.length);
        expect(defaultWorkspaceLayout().dockTabs).toEqual([]);
    });

    it("task-2183：audit 只追加在既有 7 项之后，不重排", () => {
        expect(DOCK_TAB_IDS).toEqual([
            "files",
            "code",
            "changes",
            "notes",
            "monitor",
            "members",
            "delegation",
            "audit",
        ]);
        // 新面板默认关闭：默认布局不包含 audit。
        expect(defaultWorkspaceLayout().dockTabs).not.toContain("audit");
        expect(defaultWorkspaceLayoutForViewport(1920).dockTabs).not.toContain("audit");
    });
});

describe("D-1828 mobileDrawerWidth（移动抽屉开态宽度守卫）", () => {
    it("keeps the stored width when the viewport comfortably fits it", () => {
        // 390px 手机：min(280, 374) = 280 —— 既有主路径不动。
        expect(mobileDrawerWidth(280, 390)).toBe(280);
        expect(mobileDrawerWidth(NAV_WIDTH_MAX, 390)).toBe(NAV_WIDTH_MAX);
    });

    it("never returns a negative width when the viewport has not been measured yet", () => {
        // useWindowSize 首拍为 0：旧算式 min(280, -16) = -16 ⇒ 抽屉结构性消失。
        // 负例：任何 available ≤ 0 的输入都必须退回存储宽（≥ NAV_WIDTH_MIN，标题列健在）。
        expect(mobileDrawerWidth(280, 0)).toBe(280);
        expect(mobileDrawerWidth(280, 16)).toBe(280);
        expect(mobileDrawerWidth(280, -100)).toBe(280);
    });

    it("floors at MOBILE_DRAWER_MIN_WIDTH but never beyond the viewport", () => {
        // 视口 256：available 240 ⇒ 240（下限与 available 恰好相等）。
        expect(mobileDrawerWidth(280, 256)).toBe(240);
        // 视口 200：available 184 < 下限 ⇒ 取 available（不出视口，也守「不为负」）。
        expect(mobileDrawerWidth(280, 200)).toBe(184);
    });

    it("sanitizes a corrupt stored width like every other width reader", () => {
        expect(mobileDrawerWidth(Number.NaN, 390)).toBe(NAV_WIDTH_DEFAULT);
        expect(mobileDrawerWidth(10_000, 390)).toBe(NAV_WIDTH_MAX);
        expect(mobileDrawerWidth(280, Number.NaN)).toBe(280);
    });

    it("never narrows below the title-bearing floor in any open-drawer scenario", () => {
        // 横扫：存储宽全档 × 视口 240..430，开态结果要么 = min(存储, available)，
        // 要么 = 下限（仍 ≤ available）。不存在「图标栏宽度」的输出。
        for (let viewport = 240; viewport <= 430; viewport += 1) {
            for (const stored of [NAV_WIDTH_MIN, NAV_WIDTH_DEFAULT, NAV_WIDTH_MAX]) {
                const width = mobileDrawerWidth(stored, viewport);
                const available = viewport - 16;
                expect(width).toBeGreaterThan(0);
                expect(width).toBeLessThanOrEqual(Math.max(available, 0) || NAV_WIDTH_MAX);
                expect(width).toBeGreaterThanOrEqual(
                    Math.min(MOBILE_DRAWER_MIN_WIDTH, Math.max(available, 0)),
                );
            }
        }
    });
});

/**
 * D-1829（条目 58B）：主列破 640 的一次性提示标记。
 *
 * <p>「不是每次」的判据落在这里：标记落 `xihe-main-floor-hint-shown`，`clearLayoutStorage`
 * （登出/切账号）必须把它一起清掉 —— 否则下一个账号继承「已提示」状态，永远看不到这条说明。</p>
 */
describe("task-138: dynamic pane tab ids", () => {
    const pane = (container: "main" | "right", view: string, sid?: string): string =>
        "pane:" + container + ":" + view + (sid === undefined ? "" : ":" + sid);

    it("applies the per-container capacity in canOpenPaneTab", () => {
        expect(canOpenPaneTab("main", 7)).toBe(true);
        expect(canOpenPaneTab("main", 8)).toBe(false);
        expect(canOpenPaneTab("right", 5)).toBe(true);
        expect(canOpenPaneTab("right", 6)).toBe(false);
        expect(canOpenPaneTab("right", Number.NaN)).toBe(true);
    });

    it("accepts the pane value space and rejects malformed container/view segments", () => {
        expect(isDockTabId(pane("main", "session-config", "m0"))).toBe(true);
        expect(isDockTabId("pane:not-a-container:code")).toBe(false);
        expect(isDockTabId("pane:")).toBe(false);
    });
});
