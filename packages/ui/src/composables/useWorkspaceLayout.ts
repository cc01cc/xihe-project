import { computed, ref, watch, type InjectionKey, type Ref } from "vue";
import { useWindowSize } from "@vueuse/core";
import { useRailAwareNavOpen } from "../components/sidebar/globalRailState";
import { isPaneTabId } from "../features/workspace/lib/panelTabs";
import { capFor } from "../features/workspace/lib/workTabs";
import {
    DOCK_WIDTH_DEFAULT,
    computeWorkbenchRowWidth,
    computeWorkbenchSqueeze,
    type WorkbenchSqueezeInput,
} from "../lib/workbenchGeometry";
import { type UserLayoutState } from "./useUserLayout";

/**
 * task-1867 layout geometry owner.
 *
 * <p>Only durable geometry lives in CP (`user_layout_preferences`): nav/tree/dock widths,
 * standalone session order, pinned panel views and the one-time below-floor hint.
 * Open/active tabs, collapse/focus, current column and file target are browser-tab view
 * state and belong to task-1868; they are not persisted here.</p>
 */
export * from "../lib/workbenchGeometry";

/** Retired browser keys, listed only so logout can remove leftovers from older builds. */
export const LEGACY_GLOBAL_LAYOUT_STORAGE_KEY = "xihe-layout-global";
export const LEGACY_WORKSPACE_LAYOUT_STORAGE_PREFIX = "xihe-layout-ws:";
export const LEGACY_MAIN_FLOOR_HINT_STORAGE_KEY = "xihe-main-floor-hint-shown";
export const LEGACY_PANEL_PIN_STORAGE_KEY = "xihe-panel-pins";
export const LEGACY_ORG_TREE_WIDTH_STORAGE_KEY = "xihe-org-members:tree-width";

/** Icon rail: fixed width, icon-only. */
export const RAIL_WIDTH = 56;

/** Navigation panel (default 280, range 220-360). */
export const NAV_WIDTH_DEFAULT = 280;
export const NAV_WIDTH_MIN = 220;
export const NAV_WIDTH_MAX = 360;
export const NAV_WIDTH_KEYBOARD_STEP = 16;

/** Workbench file tree column (draggable, 200-320, 240 default). */
export const TREE_WIDTH_DEFAULT = 240;
export const TREE_WIDTH_MIN = 200;
export const TREE_WIDTH_MAX = 320;
export const TREE_WIDTH_KEYBOARD_STEP = 16;
export const TREE_COLLAPSED_WIDTH = 40;

export const SPLITTER_REFERENCE_WIDTH = TREE_WIDTH_DEFAULT + 960;

export const DOCK_MAX_TABS = 6;
export const DOCK_INLINE_MIN_VIEWPORT = 1800;

export const DOCK_TAB_IDS = [
    "files",
    "code",
    "changes",
    "notes",
    "monitor",
    "members",
    "delegation",
] as const;
export type StaticDockTabId = (typeof DOCK_TAB_IDS)[number];

export type PaneTabId = `pane:${ActiveColumn}:${string}`;
export type DockTabId = StaticDockTabId | PaneTabId;

export const WORK_TAB_ID_PREFIX = "session:";
export type WorkTabId = `${typeof WORK_TAB_ID_PREFIX}${string}`;

export function isWorkTabId(value: unknown): value is WorkTabId {
    return (
        typeof value === "string" &&
        value.startsWith(WORK_TAB_ID_PREFIX) &&
        value.length > WORK_TAB_ID_PREFIX.length
    );
}

export function workTabIdForSession(sessionId: string): WorkTabId {
    return `${WORK_TAB_ID_PREFIX}${sessionId}`;
}

export function sessionIdFromWorkTab(tab: WorkTabId): string {
    return tab.slice(WORK_TAB_ID_PREFIX.length);
}

export interface GlobalLayoutState {
    navWidth: number;
}

export type DockMode = "pinned";

/**
 * Runtime workbench layout for one session/workbench mount.
 *
 * <p>`treeWidth`/`dockWidth` mirror the CP workspace preference. Collapse/focus/tabs/active
 * column are runtime-only until task-1868 gives them a tab-private store. `openTabs` and
 * `activeDockTabs` stay in this interface because the container model still reads them, but
 * no code path writes them to localStorage.</p>
 */
export interface WorkspaceLayoutState {
    treeCollapsed: boolean;
    treeWidth: number;
    dockCollapsed: boolean;
    dockWidth: number;
    dockTabs: DockTabId[];
    activeDockTab: DockTabId | null;
    activeDockTabs?: ActiveDockTabs;
    dockMode: DockMode;
    dockFocus: boolean;
    openTabs: WorkTabId[];
    activeColumn: ActiveColumn;
    openTarget: OpenTarget;
}

export type OpenTarget = "main" | "right";

export function isOpenTarget(value: unknown): value is OpenTarget {
    return value === "main" || value === "right";
}

export function clampNavWidth(width: number): number {
    if (!Number.isFinite(width)) return NAV_WIDTH_DEFAULT;
    return Math.min(NAV_WIDTH_MAX, Math.max(NAV_WIDTH_MIN, Math.round(width)));
}

export function clampTreeWidth(width: number): number {
    if (!Number.isFinite(width)) return TREE_WIDTH_DEFAULT;
    return Math.min(TREE_WIDTH_MAX, Math.max(TREE_WIDTH_MIN, Math.round(width)));
}

export function isDockMode(value: unknown): value is DockMode {
    return value === "pinned";
}

export type ActiveColumn = "main" | "right";

export function isActiveColumn(value: unknown): value is ActiveColumn {
    return value === "main" || value === "right";
}

export function isDockTabId(value: unknown): value is DockTabId {
    if (typeof value !== "string") return false;
    return (DOCK_TAB_IDS as readonly string[]).includes(value) || isPaneTabId(value);
}

export function capForDockTab(container: ActiveColumn): number {
    return capFor(container);
}

export function canOpenPaneTab(container: ActiveColumn, openTabCount: number): boolean {
    return !Number.isFinite(openTabCount) || openTabCount < capForDockTab(container);
}

export interface ActiveDockTabs {
    main: DockTabId | null;
    right: DockTabId | null;
}

export function resolveActiveDockTabs(
    value: Partial<Record<ActiveColumn, DockTabId | null>> | null | undefined,
    tabs?: readonly DockTabId[],
): ActiveDockTabs {
    const pick = (container: ActiveColumn): DockTabId | null => {
        const candidate = value?.[container];
        if (!isDockTabId(candidate)) return null;
        if (tabs && !tabs.includes(candidate)) return null;
        return candidate;
    };
    return { main: pick("main"), right: pick("right") };
}

export function canOpenDockTab(openTabCount: number): boolean {
    return !Number.isFinite(openTabCount) || openTabCount < DOCK_MAX_TABS;
}

export function clampNavWidthForViewport(width: number, viewportWidth: number): number {
    if (!Number.isFinite(viewportWidth) || viewportWidth <= 0) return clampNavWidth(width);
    const breakpointMax = viewportWidth < 1280 ? 240 : viewportWidth < 1440 ? 260 : NAV_WIDTH_MAX;
    return Math.min(clampNavWidth(width), breakpointMax);
}

export const MOBILE_DRAWER_MIN_WIDTH = 240;

export function mobileDrawerWidth(navWidth: number, viewportWidth: number): number {
    const stored = clampNavWidth(navWidth);
    const available = viewportWidth - 16;
    if (!(available > 0)) return stored;
    return Math.max(Math.min(stored, available), Math.min(MOBILE_DRAWER_MIN_WIDTH, available));
}

export function hasWorkspaceLayoutKey(_workspaceId: string): boolean {
    return false;
}

export function hasWorkspaceLayout(_workspaceId: string): boolean {
    return false;
}

export function writeWorkspaceOpenTabs(_workspaceId: string, _openTabs: WorkTabId[]): void {}

export function defaultWorkspaceLayoutForViewport(viewportWidth: number): WorkspaceLayoutState {
    const defaults = defaultWorkspaceLayout();
    const tabs: WorkspaceLayoutState["dockTabs"] = ["files", "monitor"];
    if (Number.isFinite(viewportWidth) && viewportWidth >= DOCK_INLINE_MIN_VIEWPORT) {
        return {
            ...defaults,
            dockCollapsed: false,
            dockTabs: tabs,
            activeDockTab: "files",
            activeDockTabs: { main: null, right: "files" },
        };
    }
    return {
        ...defaults,
        dockCollapsed: true,
        dockTabs: tabs,
        activeDockTab: "files",
        activeDockTabs: { main: null, right: "files" },
    };
}

export function defaultGlobalLayout(): GlobalLayoutState {
    return { navWidth: NAV_WIDTH_DEFAULT };
}

export function defaultOpenTabs(): WorkTabId[] {
    return [];
}

export function writeWorkspaceActiveDockTabs(
    _workspaceId: string,
    _next: ActiveDockTabs,
): void {}

export function defaultWorkspaceLayout(): WorkspaceLayoutState {
    return {
        treeCollapsed: false,
        treeWidth: TREE_WIDTH_DEFAULT,
        dockCollapsed: true,
        dockWidth: DOCK_WIDTH_DEFAULT,
        dockTabs: [],
        activeDockTab: null,
        activeDockTabs: { main: null, right: null },
        dockMode: "pinned",
        dockFocus: false,
        activeColumn: "main",
        openTabs: defaultOpenTabs(),
        openTarget: "right",
    };
}

export function containerOfDockTabId(id: DockTabId): ActiveColumn {
    return id.startsWith("pane:main:") ? "main" : "right";
}

export function sanitizeSessionOrder(value: unknown): string[] {
    if (!Array.isArray(value)) return [];
    const seen = new Set<string>();
    const order: string[] = [];
    for (const item of value) {
        if (typeof item !== "string" || item.trim().length === 0 || seen.has(item)) continue;
        seen.add(item);
        order.push(item);
    }
    return order;
}

export function readWorkspaceLayout(_workspaceId: string): WorkspaceLayoutState {
    return defaultWorkspaceLayout();
}

export function writeWorkspaceLayout(_workspaceId: string, _state: WorkspaceLayoutState): void {}

/**
 * tab-1867: legacy writer entrypoints remain as names because task-1868 will replace their
 * storage backend. Until that card lands they are no-ops; no localStorage key is written.
 */
export function createWorkspaceLayoutWriter(
    _workspaceId: string,
    _delayMs = 250,
): { schedule: (state: WorkspaceLayoutState) => void; flush: () => void } {
    return { schedule: () => {}, flush: () => {} };
}

export function legacyLayoutStorageKeys(): string[] {
    if (typeof localStorage === "undefined") return [];
    try {
        const keys: string[] = [
            LEGACY_GLOBAL_LAYOUT_STORAGE_KEY,
            LEGACY_MAIN_FLOOR_HINT_STORAGE_KEY,
            LEGACY_PANEL_PIN_STORAGE_KEY,
            LEGACY_ORG_TREE_WIDTH_STORAGE_KEY,
        ];
        for (let index = 0; index < localStorage.length; index += 1) {
            const key = localStorage.key(index);
            if (key?.startsWith(LEGACY_WORKSPACE_LAYOUT_STORAGE_PREFIX)) keys.push(key);
        }
        return [...new Set(keys)];
    } catch {
        return [];
    }
}

export type WorkbenchSqueezeDemand = Omit<
    WorkbenchSqueezeInput,
    "workbenchWidth" | "navPanelWidth"
>;

export const WORKSPACE_LAYOUT_KEY: InjectionKey<ReturnType<typeof useWorkspaceLayout>> =
    Symbol("xihe-workspace-layout");

export interface WorkspaceLayoutOptions {
    isMobile: Ref<boolean>;
    globalLayout: UserLayoutState;
}

export function useWorkspaceLayout(options: WorkspaceLayoutOptions) {
    const navSourceWidth = computed(() => options.globalLayout.values.value?.navWidth);
    const navOpenWidth = ref(navSourceWidth.value ?? NAV_WIDTH_DEFAULT);
    const storedNavOpen = ref(!options.isMobile.value);
    const navOpen = useRailAwareNavOpen(storedNavOpen);
    /** CP loads and other-tab broadcasts must not be echoed back as a PATCH. */
    let applyingRemoteWidth = false;

    watch(
        navSourceWidth,
        (width) => {
            if (typeof width !== "number") return;
            applyingRemoteWidth = true;
            navOpenWidth.value = clampNavWidth(width);
            applyingRemoteWidth = false;
        },
        { immediate: true },
    );

    const navWidth = computed(() => clampNavWidth(navOpenWidth.value));
    const { width: viewportWidth } = useWindowSize();
    const effectiveNavWidth = computed(() =>
        clampNavWidthForViewport(navWidth.value, viewportWidth.value),
    );
    const railWidth = computed(() => RAIL_WIDTH);

    const workbenchDemand = ref<WorkbenchSqueezeDemand | null>(null);
    function setWorkbenchDemand(demand: WorkbenchSqueezeDemand | null): void {
        workbenchDemand.value = demand;
    }

    const requestedNavPanelWidth = computed(() => (navOpen.value ? effectiveNavWidth.value : 0));

    const workbenchRowWidth = computed(() =>
        computeWorkbenchRowWidth({
            viewportWidth: viewportWidth.value || 0,
            bodyWidth: typeof document !== "undefined" ? document.body?.clientWidth : 0,
            offset: options.isMobile.value ? 0 : RAIL_WIDTH + requestedNavPanelWidth.value,
            overhead: workbenchDemand.value?.chromeOverheadMeasured,
        }),
    );

    const squeeze = computed(() => {
        const workbenchWidth = workbenchRowWidth.value;
        const demand = workbenchDemand.value;
        if (!demand) return { mainWidth: workbenchWidth, navYielded: false };
        return computeWorkbenchSqueeze({
            workbenchWidth,
            ...demand,
            navPanelWidth: requestedNavPanelWidth.value,
        });
    });

    const navYielded = computed(() => squeeze.value.navYielded);
    const navPanelWidth = computed(() =>
        navOpen.value && !navYielded.value ? effectiveNavWidth.value : 0,
    );
    const mainOffset = computed(() =>
        options.isMobile.value ? 0 : railWidth.value + navPanelWidth.value,
    );

    function toggleNav(): void {
        navOpen.value = !navOpen.value;
    }

    function setNavOpen(open: boolean): void {
        navOpen.value = open;
    }

    function setNavWidth(width: number): void {
        const next = clampNavWidth(width);
        navOpenWidth.value = next;
        if (applyingRemoteWidth || options.isMobile.value) return;
        options.globalLayout.preview({
            expectedRevision: options.globalLayout.revision.value,
            navWidth: next,
        });
    }

    function nudgeNavWidth(delta: number): void {
        setNavWidth(navWidth.value + delta);
    }

    function resetNavWidth(): void {
        setNavWidth(NAV_WIDTH_DEFAULT);
    }

    return {
        navOpen,
        navWidth,
        effectiveNavWidth,
        workbenchWidth: workbenchRowWidth,
        requestedNavPanelWidth,
        navYielded,
        squeeze,
        setWorkbenchDemand,
        railWidth,
        navPanelWidth,
        mainOffset,
        toggleNav,
        setNavOpen,
        setNavWidth,
        nudgeNavWidth,
        resetNavWidth,
        flush: options.globalLayout.saveNow,
        globalLayout: options.globalLayout,
        layoutReady: computed(() => options.globalLayout.ready.value),
    };
}
