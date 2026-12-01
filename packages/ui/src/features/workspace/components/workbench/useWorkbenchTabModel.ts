import { computed, onBeforeUnmount, onMounted, ref, watch, type Ref } from "vue";
import { toast } from "vue-sonner";
import {
    DOCK_TAB_IDS,
    canOpenPaneTab,
    isDockTabId,
    writeWorkspaceActiveDockTabs,
    writeWorkspaceOpenTabs,
    type ActiveDockTabs,
    type DockTabId,
    type WorkspaceLayoutState,
} from "../../../../composables/useWorkspaceLayout";
import type { ContainerId } from "../../lib/containers";
import {
    SESSION_CONFIG_VIEW,
    isPaneView,
    paneTabContainer,
    paneTabId,
    paneTabSessionId,
    paneTabView,
} from "../../lib/panelTabs";
import {
    resolveMoveKey,
    resolveNavKey,
    rowsForMode,
    type ContainerRow,
    type ContainerRowKeyPayload,
} from "../../lib/containerTabNav";
import { installPanelShortcuts } from "../../composables/usePanelShortcuts";
import {
    dockPanelDefinition,
    dockTabLabel,
    dockTabLabelWithObject,
    type DockTab,
} from "../workspaceDockTabs";
import {
    closeWorkspaceTab,
    selectWorkspaceTab,
    workspaceTabBarState,
} from "../workspaceTabBarContext";
import type { BlankDockTab } from "./useWorkbenchLayoutState";
import {
    parseWorkTab,
    parseSessionRightTabId,
    parseSessionMainTabId,
    sessionMainLayoutKey,
    sessionMainTabId,
    sessionRightLayoutKey,
    sessionRightTabId,
    workTabIdForSession,
    type WorkTabId,
} from "../../lib/workTabs";

interface WorkbenchTabOptions {
    workspaceId: () => string;
    sessionId: () => string | null;
    isMobile: () => boolean;
    activeFileName: () => string | null;
    t: (key: string) => string;
    layout: Ref<WorkspaceLayoutState>;
    blankTabs: Ref<Record<ContainerId, BlankDockTab | null>>;
    activeBlankId: Ref<string | null>;
    dockOpen: Ref<boolean>;
    activeDockTab: Ref<string | null>;
    containerMode: Ref<"desktop" | "single">;
    mainVisible: Ref<boolean>;
    rightVisible: Ref<boolean>;
    revealRightColumn: () => void;
    collapseDock: () => void;
    clearBlankTab: (container: ContainerId) => boolean;
    flushLayout: () => void;
}

/**
 * 页签的容器归属：pane id 自带容器，裸 8 值恒右栏 —— 与 `lib/containers.ts#containerOf`
 * 同一口径（本组件只在「按哪一栏的额度记账 / 写哪一栏的激活态」两处需要它）。
 */
export function containerOfDockTab(id: DockTabId): ContainerId {
    return paneTabContainer(id) ?? "right";
}

interface StoredSessionRightTabs {
    tabs: DockTabId[];
    activeId: DockTabId | null;
}

function sameTabs(left: readonly string[], right: readonly string[]): boolean {
    return left.length === right.length && left.every((id, index) => id === right[index]);
}

function readStoredSessionRightTabs(
    workspaceId: string,
    sessionId: string,
): StoredSessionRightTabs | null {
    if (typeof localStorage === "undefined") return null;
    try {
        const raw = localStorage.getItem(sessionRightLayoutKey(workspaceId, sessionId));
        if (!raw) return null;
        const parsed = JSON.parse(raw) as { tabs?: unknown; activeId?: unknown } | null;
        if (!parsed || !Array.isArray(parsed.tabs)) return null;
        const tabs: DockTabId[] = [];
        for (const value of parsed.tabs) {
            const scoped = parseSessionRightTabId(value);
            if (
                !scoped ||
                scoped.sessionId !== sessionId ||
                !isDockTabId(scoped.tabId) ||
                containerOfDockTab(scoped.tabId) !== "right" ||
                (paneTabView(scoped.tabId) === SESSION_CONFIG_VIEW &&
                    paneTabSessionId(scoped.tabId) !== sessionId) ||
                tabs.includes(scoped.tabId)
            ) {
                continue;
            }
            tabs.push(scoped.tabId);
        }
        const active = parseSessionRightTabId(parsed.activeId);
        const activeId =
            active?.sessionId === sessionId &&
            isDockTabId(active.tabId) &&
            tabs.includes(active.tabId)
                ? active.tabId
                : (tabs[0] ?? null);
        return { tabs, activeId };
    } catch {
        return null;
    }
}

function writeStoredSessionRightTabs(
    workspaceId: string,
    sessionId: string,
    state: StoredSessionRightTabs,
): void {
    if (typeof localStorage === "undefined") return;
    try {
        localStorage.setItem(
            sessionRightLayoutKey(workspaceId, sessionId),
            JSON.stringify({
                tabs: state.tabs.map((id) => sessionRightTabId(sessionId, id)),
                activeId:
                    state.activeId === null ? null : sessionRightTabId(sessionId, state.activeId),
            }),
        );
    } catch {
        // Layout persistence is best-effort; the current in-memory scope stays usable.
    }
}

type ScopedMainTabId = WorkTabId | DockTabId;
type SessionRouteTabId = Extract<WorkTabId, `session:${string}`>;

interface StoredSessionMainTabs {
    tabs: ScopedMainTabId[];
    activeId: DockTabId | null;
}

function mainTabForSession(value: unknown, sessionId: string): ScopedMainTabId | null {
    if (typeof value !== "string") return null;
    if (isDockTabId(value)) {
        if (containerOfDockTab(value) !== "main") return null;
        if (paneTabView(value) === SESSION_CONFIG_VIEW && paneTabSessionId(value) !== sessionId) {
            return null;
        }
        return value;
    }
    const tab = parseWorkTab(value);
    return tab?.sessionId === sessionId && tab.view === "chat" ? tab.id : null;
}

function readStoredSessionMainTabs(
    workspaceId: string,
    sessionId: string,
): StoredSessionMainTabs | null {
    if (typeof localStorage === "undefined") return null;
    try {
        const raw = localStorage.getItem(sessionMainLayoutKey(workspaceId, sessionId));
        if (!raw) return null;
        const parsed = JSON.parse(raw) as { tabs?: unknown; activeId?: unknown } | null;
        if (!parsed || !Array.isArray(parsed.tabs)) return null;
        const tabs: ScopedMainTabId[] = [];
        for (const value of parsed.tabs) {
            const scoped = parseSessionMainTabId(value);
            if (!scoped || scoped.sessionId !== sessionId) continue;
            const tab = mainTabForSession(scoped.tabId, sessionId);
            if (tab !== null && !tabs.includes(tab)) tabs.push(tab);
        }
        const active = parseSessionMainTabId(parsed.activeId);
        const activeTab =
            active?.sessionId === sessionId ? mainTabForSession(active.tabId, sessionId) : null;
        const activeId =
            activeTab !== null && isDockTabId(activeTab) && tabs.includes(activeTab)
                ? activeTab
                : null;
        return { tabs, activeId };
    } catch {
        return null;
    }
}

function writeStoredSessionMainTabs(
    workspaceId: string,
    sessionId: string,
    state: StoredSessionMainTabs,
): void {
    if (typeof localStorage === "undefined") return;
    try {
        localStorage.setItem(
            sessionMainLayoutKey(workspaceId, sessionId),
            JSON.stringify({
                tabs: state.tabs.map((id) => sessionMainTabId(sessionId, id)),
                activeId:
                    state.activeId === null ? null : sessionMainTabId(sessionId, state.activeId),
            }),
        );
    } catch {
        // Layout persistence is best-effort; the current in-memory scope stays usable.
    }
}

export function useWorkbenchTabModel(options: WorkbenchTabOptions) {
    /**
     * task-174（S2b）：容器内页签行。**数据来自 `WorkspaceTabBar` 的上下文**（路由仍是唯一
     * writer），容器归属只经 `containerOf` 这一处派生；本组件不读 localStorage、不改布局。
     * 挂载时 claim 顶部全局行，卸载时释放 —— 离开工作台的路由不会因此失去页签入口。
     */
    const tabBarContext = workspaceTabBarState();
    let releaseTabRowClaim: (() => void) | null = null;
    onMounted(() => {
        releaseTabRowClaim = tabBarContext.claim();
    });
    onBeforeUnmount(() => {
        releaseTabRowClaim?.();
        releaseTabRowClaim = null;
    });

    const scopedMainTabs = ref<ScopedMainTabId[]>([]);
    const scopedActiveMainTab = ref<DockTabId | null>(null);
    const scopedRightTabs = ref<DockTabId[]>([]);
    const scopedActiveRightTab = ref<DockTabId | null>(null);
    let scopeWorkspaceId = "";
    let scopeSessionId: string | null = null;

    function routeTabsFrom(tabs: readonly ScopedMainTabId[]): SessionRouteTabId[] {
        if (!scopeSessionId) return [];
        return tabs.filter((id): id is SessionRouteTabId => {
            const tab = parseWorkTab(id);
            return tab?.sessionId === scopeSessionId && tab.view === "chat";
        });
    }

    function mainDockTabIdsFrom(tabs: readonly ScopedMainTabId[]): DockTabId[] {
        return tabs.filter(
            (id): id is DockTabId => isDockTabId(id) && containerOfDockTab(id) === "main",
        );
    }

    function mainDockTabIds(): DockTabId[] {
        return mainDockTabIdsFrom(scopedMainTabs.value);
    }

    function applySessionScopeToLayout(collapseWhenEmpty = false): void {
        const mainTabs = mainDockTabIds();
        const nextDockTabs = [...mainTabs, ...scopedRightTabs.value];
        // The dock-tabs deep watcher must not copy another session's saved projection
        // into the newly entered session while this write is in flight.
        rightScopeProjectionGuard = scopedRightTabs.value.slice();
        options.layout.value.dockTabs = nextDockTabs;
        const activeMain =
            scopedActiveMainTab.value !== null && mainTabs.includes(scopedActiveMainTab.value)
                ? scopedActiveMainTab.value
                : null;
        scopedActiveMainTab.value = activeMain;
        const active = options.layout.value.activeDockTabs ?? {
            main: null,
            right: null,
        };
        options.layout.value.activeDockTabs = {
            ...active,
            main: activeMain,
            right: scopedActiveRightTab.value,
        };
        options.layout.value.activeDockTab = scopedActiveRightTab.value;
        if (scopeWorkspaceId && !options.isMobile()) {
            writeWorkspaceOpenTabs(scopeWorkspaceId, routeTabsFrom(scopedMainTabs.value));
        }
        if (collapseWhenEmpty && scopedRightTabs.value.length === 0) {
            options.layout.value.dockCollapsed = true;
            options.layout.value.dockFocus = false;
        }
    }

    function commitDockTabs(nextDockTabs: readonly DockTabId[]): void {
        const nextRightTabs = nextDockTabs.filter(
            (id) =>
                containerOfDockTab(id) === "right" &&
                (paneTabView(id) !== SESSION_CONFIG_VIEW ||
                    paneTabSessionId(id) === options.sessionId()),
        );
        const nextMainTabs = nextDockTabs.filter((id) => containerOfDockTab(id) === "main");
        const routeTabs = routeTabsFrom(scopedMainTabs.value);
        scopedMainTabs.value = [...routeTabs, ...nextMainTabs];
        if (
            scopedActiveMainTab.value !== null &&
            !nextMainTabs.includes(scopedActiveMainTab.value)
        ) {
            scopedActiveMainTab.value = nextMainTabs[0] ?? null;
        }
        rightScopeProjectionGuard = nextRightTabs.slice();
        scopedRightTabs.value = nextRightTabs;
        options.layout.value.dockTabs = [...nextMainTabs, ...nextRightTabs];
        if (options.workspaceId() && !options.isMobile()) {
            writeWorkspaceOpenTabs(options.workspaceId(), routeTabs);
        }
    }

    function persistMainScope(
        workspaceId: string,
        sessionId: string,
        state: StoredSessionMainTabs,
    ): void {
        writeStoredSessionMainTabs(workspaceId, sessionId, state);
    }

    function persistRightScope(
        workspaceId: string,
        sessionId: string,
        state: StoredSessionRightTabs,
    ): void {
        writeStoredSessionRightTabs(workspaceId, sessionId, state);
    }

    /**
     * D-1978 first open in a workspace: the geometry defaults still carry the
     * right-rail seed (files + monitor) while no session has persisted a rail yet.
     * That seed belongs to the first session only; once the rail reaches zero tabs
     * it must stay zero, not be resurrected from the workspace snapshot.
     */
    let rightSeedConsumed = false;
    /** Tabs of this session were restored from the session-scoped store, not the workspace seed. */
    let rightScopePersisted = false;
    let rightScopeProjectionGuard: DockTabId[] | null = null;

    /**
     * D-1991：主区与右栏都属于当前会话。切换会话时两套页签和活动项一起切换；
     * workspace 键只接收当前会话的投影，不反过来充当另一个会话的 fallback。
     */
    watch(
        () => [options.workspaceId(), options.sessionId()] as const,
        ([workspaceId, sessionId]) => {
            const previousWorkspaceId = scopeWorkspaceId;
            const previousSessionId = scopeSessionId;
            if (previousWorkspaceId && previousSessionId) {
                persistMainScope(previousWorkspaceId, previousSessionId, {
                    tabs: scopedMainTabs.value,
                    activeId: scopedActiveMainTab.value,
                });
                persistRightScope(previousWorkspaceId, previousSessionId, {
                    tabs: scopedRightTabs.value,
                    activeId: scopedActiveRightTab.value,
                });
            }

            scopeWorkspaceId = workspaceId;
            scopeSessionId = sessionId;
            if (previousSessionId !== sessionId || previousWorkspaceId !== workspaceId) {
                options.clearBlankTab("main");
                options.clearBlankTab("right");
            }

            if (!sessionId) {
                scopedMainTabs.value = [];
                scopedActiveMainTab.value = null;
                scopedRightTabs.value = [];
                scopedActiveRightTab.value = null;
                applySessionScopeToLayout(true);
                return;
            }

            const storedMain = readStoredSessionMainTabs(workspaceId, sessionId);
            const chatTab = workTabIdForSession(sessionId, "chat");
            const restoredMain = storedMain?.tabs.slice() ?? [];
            if (!restoredMain.includes(chatTab)) restoredMain.unshift(chatTab);
            scopedMainTabs.value = restoredMain;
            scopedActiveMainTab.value = storedMain?.activeId ?? null;

            const stored = readStoredSessionRightTabs(workspaceId, sessionId);
            // D-1978: the right rail belongs to one session. `xihe-layout-ws:<workspace>`
            // only stores layout geometry + the current session's projection; it is not a
            // seed for every session. Replaying it here put A's tabs into B on reload.
            // The only seed is the first session opened by this mount; the workspace
            // writer strips right-rail tabs after that, so later sessions cannot replay it.
            const seededTabs =
                !rightSeedConsumed && stored === null
                    ? options.layout.value.dockTabs.filter(
                          (id) => containerOfDockTab(id) === "right" && paneTabView(id) === null,
                      )
                    : [];
            rightSeedConsumed = true;
            // A seeded first-run rail is a legitimate session projection too: once
            // written to the session store it must no longer be re-read from a
            // workspace snapshot carrying a different session.
            rightScopePersisted = true;
            scopedRightTabs.value = stored?.tabs ?? seededTabs;
            scopedActiveRightTab.value = stored?.activeId ?? scopedRightTabs.value[0] ?? null;
            applySessionScopeToLayout();
            if (!storedMain) {
                persistMainScope(workspaceId, sessionId, {
                    tabs: scopedMainTabs.value,
                    activeId: scopedActiveMainTab.value,
                });
            }
            if (!stored) {
                persistRightScope(workspaceId, sessionId, {
                    tabs: scopedRightTabs.value,
                    activeId: scopedActiveRightTab.value,
                });
            }
        },
        { immediate: true, flush: "sync" },
    );

    watch(
        () => options.layout.value.dockTabs,
        (tabs) => {
            if (!scopeSessionId) return;
            if (rightScopeProjectionGuard !== null) {
                const guarded = rightScopeProjectionGuard;
                rightScopeProjectionGuard = null;
                const rightInLayout = tabs.filter((id) => containerOfDockTab(id) === "right");
                if (sameTabs(rightInLayout, guarded)) return;
            }
            const next = tabs.filter(
                (id) =>
                    containerOfDockTab(id) === "right" &&
                    (paneTabView(id) !== SESSION_CONFIG_VIEW ||
                        paneTabSessionId(id) === scopeSessionId),
            );
            // D-1978: after a session scope is established, the session store is the
            // right-rail authority. Only a legacy workspace payload (no session store)
            // seeds the rail; later workspace snapshots are geometry + main projection.
            if (!rightScopePersisted && !sameTabs(scopedRightTabs.value, next)) {
                scopedRightTabs.value = next;
            }
            const activeId =
                options.layout.value.activeDockTabs?.right ?? options.layout.value.activeDockTab;
            if (isDockTabId(activeId) && next.includes(activeId)) {
                scopedActiveRightTab.value = activeId;
            } else if (
                scopedActiveRightTab.value === null ||
                !next.includes(scopedActiveRightTab.value)
            ) {
                scopedActiveRightTab.value = next[0] ?? null;
            }
        },
        { deep: true },
    );

    watch(
        () => options.layout.value.activeDockTabs?.right ?? options.layout.value.activeDockTab,
        (activeId) => {
            if (
                scopeSessionId &&
                isDockTabId(activeId) &&
                scopedRightTabs.value.includes(activeId)
            ) {
                scopedActiveRightTab.value = activeId;
            } else if (scopedRightTabs.value.length === 0) {
                scopedActiveRightTab.value = null;
            }
        },
    );

    watch(
        () => options.layout.value.activeDockTabs?.main,
        (activeId) => {
            if (scopeSessionId && isDockTabId(activeId) && mainDockTabIds().includes(activeId)) {
                scopedActiveMainTab.value = activeId;
            } else if (mainDockTabIds().length === 0) {
                scopedActiveMainTab.value = null;
            }
        },
    );

    watch(
        [scopedMainTabs, scopedActiveMainTab],
        ([tabs, activeId]) => {
            if (!scopeWorkspaceId || !scopeSessionId) return;
            persistMainScope(scopeWorkspaceId, scopeSessionId, { tabs, activeId });
            if (!options.isMobile()) {
                writeWorkspaceOpenTabs(scopeWorkspaceId, routeTabsFrom(tabs));
            }
        },
        { deep: true },
    );

    watch(
        [scopedRightTabs, scopedActiveRightTab],
        ([tabs, activeId]) => {
            if (!scopeWorkspaceId || !scopeSessionId) return;
            persistRightScope(scopeWorkspaceId, scopeSessionId, { tabs, activeId });
            rightScopePersisted = true;
        },
        { deep: true },
    );

    onBeforeUnmount(() => {
        if (scopeWorkspaceId && scopeSessionId) {
            persistMainScope(scopeWorkspaceId, scopeSessionId, {
                tabs: scopedMainTabs.value,
                activeId: scopedActiveMainTab.value,
            });
            persistRightScope(scopeWorkspaceId, scopeSessionId, {
                tabs: scopedRightTabs.value,
                activeId: scopedActiveRightTab.value,
            });
        }
    });

    const mainContainerTabs = computed(() => {
        const pages = new Map(tabBarContext.tabs.value.map((tab) => [tab.id, tab]));
        return routeTabsFrom(scopedMainTabs.value).map((id) => {
            const page = pages.get(id);
            return {
                id,
                label: page?.label ?? options.t("workspace.tabChatFallback"),
                closable: page?.closable ?? true,
            };
        });
    });
    const mainDockTabs = computed<DockTab[]>(() =>
        mainDockTabIds().map((id) => ({
            id,
            label: dockTabLabelWithObject(id, options.t, options.activeFileName()),
            movable: true,
        })),
    );
    const mainBlankTab = computed(() => options.blankTabs.value.main);
    const mainRowTabs = computed(() => [
        ...mainContainerTabs.value,
        ...mainDockTabs.value.map((tab) => ({ ...tab, closable: true })),
        ...(mainBlankTab.value
            ? [
                  {
                      id: mainBlankTab.value.id,
                      label: options.t("workspace.blankTab"),
                      closable: true,
                  },
              ]
            : []),
    ]);
    const activeMainDockTab = computed(() => {
        const id = options.layout.value.activeDockTabs?.main;
        return id && mainDockTabs.value.some((tab) => tab.id === id) ? id : null;
    });
    const activeMainBlank = computed(() =>
        mainBlankTab.value?.id === options.activeBlankId.value ? mainBlankTab.value : null,
    );
    const mainContainerActiveId = computed(() => {
        if (activeMainBlank.value) return activeMainBlank.value.id;
        return (
            activeMainDockTab.value ??
            tabBarContext.activeId.value ??
            mainContainerTabs.value[0]?.id ??
            null
        );
    });

    const containerNavStatus = ref("");

    function focusContainerTab(container: ContainerId, tabId: string): void {
        // D-1777/D-1778：右栏行页签 testid 沿用既有 dock-tab-* 契约（66+ 消费点，不得改名），
        // 所以在行内按 data-tab-id 找；main 行仍走 workspace-container-tab-<container>-<id>。
        // task-144 ①（P0，a11y）：**选择器必须落在页签本体上**。`data-tab-id` 与 `role="tab"`
        // 挂在**同一个** `TabsTrigger`（`WorkspaceContainerTabs.vue:157-166`）⇒ 旧的
        // `[data-tab-id="X"] [role="tab"]`（后代选择器）恒匹配 0 个，`.focus()` 无声 no-op：
        // F6 的右栏一半完全不通且控制台干净（真浏览器实测：修前 activeElement 停在
        // `workspace-container-tab-main-*`，右栏行选择器命中 0 / 新选择器命中 1）。
        const selector =
            container === "right"
                ? '[data-testid="workspace-container-tabs"][data-container="right"] [data-tab-id="' +
                  tabId +
                  '"]'
                : '[data-testid="workspace-container-tab-' + container + "-" + tabId + '"]';
        document.querySelector<HTMLElement>(selector)?.focus();
    }

    /**
     * 右栏容器里**属于右栏**的页签。task-129：持久化数组是**一份**（138 的口径），里面可以同时躺着
     * `pane:main:*` 与右栏页签；右栏行/右栏 body 只能渲染自己那一栏的 —— 不过滤的话主栏页签会
     * 在右栏行里多画一遍（同一 id 两处渲染）。
     */
    const dockTabs = computed<DockTab[]>(() =>
        scopedRightTabs.value.map((id) => ({
            id,
            label: dockTabLabelWithObject(id, options.t, options.activeFileName()),
            movable: true,
        })),
    );

    /** 右栏里的 pane 形态页签（今天只有 session-config）：面板体由 `WorkspaceDockPanelContent` 渲染。 */
    const paneDockTabs = computed(() =>
        dockTabs.value.filter((tab) => paneTabView(tab.id) !== null),
    );

    /**
     * 当前会话的「会话配置」容器页签 id（task-129 / D-1907 rev10）。
     *
     * <p>为什么落在**右栏**：主栏「+」自 task-140 起是「组件选择器」，选中的组件一律开进右栏
     * dock（`openDockTab` 的历史语义，8 个静态面板都这样）—— 会话配置跟它们同列，落点也必须同栏，
     * 否则同一个「+」里两个动作的去向不一致。`pane:main:*` 的面板体宿主是 task-150 的事。</p>
     *
     * <p>无会话（新建态）⇒ `null`：没有 sid 就构造不出合法 pane id，宁可不列这一项。</p>
     */
    const sessionConfigTabId = computed<DockTabId | null>(() => {
        const id = paneTabId("right", SESSION_CONFIG_VIEW, options.sessionId());
        return isDockTabId(id) ? id : null;
    });

    /**
     * D-1777/D-1778（task-65 A 段）：右栏容器行页签 = dock 页签（含 files 树面板）。
     * 与 WorkspaceDock 的 chips 同一份数据（Q2：复用既有 dock tab 数据，不新造 IA）。
     */
    const rightTabsForDock = computed<DockTab[]>(() => {
        const blank = options.blankTabs.value.right;
        return blank
            ? [
                  ...dockTabs.value,
                  { id: blank.id, label: options.t("workspace.blankTab"), movable: false },
              ]
            : dockTabs.value;
    });
    const rightContainerTabs = computed(() =>
        rightTabsForDock.value.map((tab) => ({ id: tab.id, label: tab.label, closable: true })),
    );

    /** files（目录树）面板开没开：树是右栏的一个 dock 页签（D-1777/D-1778 第 10 行 (a)）。 */
    const filesPanelOpen = computed(() => scopedRightTabs.value.includes("files"));

    /**
     * 右栏行渲染与否（F6 的可遍历行必须真的渲染了，containerTabNav 的约定）。
     *
     * <p>**task-144 ③**（Lead 2026-11-17 批）：折叠 `treeCollapsed` **不再移走整行** ——
     * 行是否存在只由 `dockOpen` 决定。</p>
     */
    const rightRowRendered = computed(() => options.dockOpen.value && options.rightVisible.value);

    /**
     * task-184（D-1600 ①②）：渲染出来的容器行，顺序 = 渲染顺序。
     * D-1777/D-1778：行集合 = {main, right}；右栏行在 dock 渲染时恒存在（折叠只收 files 面板体，
     * task-144 ③ —— 折叠态按 F6 仍能落到右栏行激活页签，真浏览器实测 activeElement=dock-tab-monitor）。
     */
    const containerRows = computed<ContainerRow[]>(() => {
        const rows: ContainerRow[] = [
            {
                container: "main",
                tabs: mainRowTabs.value,
                activeId: mainContainerActiveId.value,
            },
        ];
        if (rightRowRendered.value) {
            rows.push({
                container: "right",
                tabs: rightContainerTabs.value,
                activeId: options.activeDockTab.value,
            });
        }
        return [
            ...rowsForMode(rows, options.containerMode.value, options.layout.value.activeColumn),
        ];
    });

    function onContainerRowKey(payload: ContainerRowKeyPayload): void {
        if (payload.direction === null) {
            const outcome = resolveNavKey(payload.key, {
                rows: containerRows.value,
                current: payload.container,
                shift: payload.shift,
            });
            // 单行/没有行 ⇒ 什么都不做、也**不 preventDefault**（不夺走浏览器级 F6，`D-1600` ②）。
            if (outcome.kind !== "focus") return;
            payload.event.preventDefault();
            focusContainerTab(outcome.container, outcome.tabId);
            return;
        }
        const outcome = resolveMoveKey(payload.direction, {
            rows: containerRows.value,
            current: payload.container,
        });
        // 先清空再写：重复按同一个键时也要重新播报（aria-live 只在文本变化时说话）。
        containerNavStatus.value = "";
        containerNavStatus.value = options.t(
            outcome.reason === "no-neighbor"
                ? "workspace.containerMoveNoNeighbor"
                : "workspace.containerMoveModelPending",
        );
    }

    /**
     * 让某个页签成为**它所在容器**的活动页签，并把活动态立刻分片落盘。
     *
     * <p>task-129 接线：`writeWorkspaceActiveDockTabs`（task-138 建好、此前无产品调用方）就是在这里
     * 用上的 —— 激活态由点击驱动，而整份写被几何动作去抖合并（250ms）；不立刻写，刷新落在窗口里
     * 就回到挂载时的值。整份写的读侧本来就「内存容器态 → 分片 → 旧镜像」三路兜底（task-126 口径），
     * 这里只补即时那一笔，不新增第二份真源。</p>
     *
     * <p>pane 页签的容器写在 id 里（138），所以激活态必须写进**对应那一栏**的槽位；旧镜像
     * `activeDockTab` 只跟随右栏（兼容期 ADR：它恒等于 right 的值）。</p>
     */
    function activateDockTab(id: DockTabId, container: ContainerId): void {
        options.activeBlankId.value = null;
        const current: ActiveDockTabs = options.layout.value.activeDockTabs ?? {
            main: null,
            right: null,
        };
        const next: ActiveDockTabs =
            container === "main" ? { ...current, main: id } : { ...current, right: id };
        options.layout.value.activeDockTabs = next;
        if (container === "main") {
            scopedActiveMainTab.value = id;
        } else {
            scopedActiveRightTab.value = id;
            options.layout.value.activeDockTab = id;
            options.layout.value.dockCollapsed = false;
            options.revealRightColumn();
        }
        if (options.workspaceId() && !options.isMobile()) {
            writeWorkspaceActiveDockTabs(options.workspaceId(), next);
        }
    }

    /**
     * 打开（或聚焦）一个 dock 页签。
     *
     * <p>返回「有没有真的打开」：额度满而被拒 ⇒ `false`，调用方据此决定要不要吞掉按键
     * （task-1534 的快捷键：没打开就 `preventDefault` 等于把键抢走做一次 no-op）。</p>
     */
    function openDockTab(id: DockTabId): boolean {
        // task-6（DSD-1453）：静态 context 页签退役后，任何按旧 id 的调用（旧载荷回放、exposed
        // 手写调用）都不许把页签塞回页签行 —— 值域校验是这条红线的唯一落点。
        if (!isDockTabId(id)) return false;
        const container = containerOfDockTab(id);
        const boundSessionId = paneTabSessionId(id);
        if (container === "right" && !options.sessionId()) return false;
        if (boundSessionId !== null && boundSessionId !== options.sessionId()) return false;
        const tabs = container === "right" ? scopedRightTabs.value : mainDockTabIds();
        if (!tabs.includes(id)) {
            // PLAN-0626 D26-06: the cap is a visible refusal, never a silent no-op.
            // task-129：额度**按容器**记（138 的 `capFor`：main 8 / right 6）—— 右栏开满不该吃掉
            // 主栏额度，主栏页签也不该把右栏挤没。右栏口径与旧的全局 6 相同（裸 id 恒右栏）。
            const used = tabs.filter((tab) => containerOfDockTab(tab) === container).length;
            if (!canOpenPaneTab(container, used)) {
                toast.warning(options.t("workspace.dockTabsFull"));
                return false;
            }
            commitDockTabs([...mainDockTabIds(), ...scopedRightTabs.value, id]);
        }
        activateDockTab(id, container);
        return true;
    }

    /** 空白页签内的面板选择：目录复用注册表，不维护第二份清单。 */
    const panelChoices = computed(() => {
        // task-1534：目录带 `view`（钉住偏好与快捷键都按 view 索引；这里 id 恒等于 view）。
        const entries: Array<{
            id: string;
            view: string;
            label: string;
            multiInstance: boolean;
        }> = DOCK_TAB_IDS.map((id) => ({
            id,
            view: id,
            label: dockTabLabel(id, options.t),
            multiInstance: dockPanelDefinition(id)?.multiInstance === true,
        }));
        if (sessionConfigTabId.value !== null) {
            entries.push({
                id: SESSION_CONFIG_VIEW,
                view: SESSION_CONFIG_VIEW,
                label: options.t("workspace.panelSessionConfig"),
                multiInstance: false,
            });
        }
        return entries;
    });

    function panelTabIdFor(container: ContainerId, view: string): DockTabId | null {
        if (!isPaneView(view)) return null;
        if (container === "right" && !options.sessionId()) return null;
        if (view === SESSION_CONFIG_VIEW) {
            if (!options.sessionId()) return null;
            // D-1978：会话配置只有右栏一个内容入口；即使从主栏选择器触发，也落到右栏。
            const configId = paneTabId("right", SESSION_CONFIG_VIEW, options.sessionId());
            return isDockTabId(configId) ? configId : null;
        }
        const id = container === "main" ? paneTabId("main", view) : view;
        return isDockTabId(id) ? id : null;
    }

    function choosePanel(container: ContainerId, view: string): void {
        const id = panelTabIdFor(container, view);
        if (id === null) return;
        options.clearBlankTab(container);
        openDockTab(id);
    }

    function clearMainDockActive(): void {
        const current = options.layout.value.activeDockTabs ?? { main: null, right: null };
        if (current.main === null) return;
        const next: ActiveDockTabs = { ...current, main: null };
        options.layout.value.activeDockTabs = next;
        scopedActiveMainTab.value = null;
        if (options.workspaceId() && !options.isMobile()) {
            writeWorkspaceActiveDockTabs(options.workspaceId(), next);
        }
    }

    function selectMainTab(id: string): void {
        if (mainBlankTab.value?.id === id) {
            options.activeBlankId.value = id;
            return;
        }
        if (mainDockTabs.value.some((tab) => tab.id === id)) {
            options.activeBlankId.value = null;
            activateDockTab(id as DockTabId, "main");
            return;
        }
        if (!mainContainerTabs.value.some((tab) => tab.id === id)) return;
        options.activeBlankId.value = null;
        clearMainDockActive();
        selectWorkspaceTab(id);
    }

    function closeMainTab(id: string): void {
        if (options.blankTabs.value.main?.id === id) {
            options.clearBlankTab("main");
            return;
        }
        if (isDockTabId(id)) {
            closeDockTab(id);
            return;
        }
        if (!routeTabsFrom(scopedMainTabs.value).includes(id as SessionRouteTabId)) return;
        scopedMainTabs.value = scopedMainTabs.value.filter((tab) => tab !== id);
        if (scopedActiveMainTab.value === id) scopedActiveMainTab.value = null;
        closeWorkspaceTab(id);
    }

    /**
     * 工具带面板簇（六个图标，task-137 才下线）的切换语义。
     *
     * <p>task-88 ③：点**已激活**的面板图标必须只是聚焦它，**不能把整列收起来** —— 那一版
     * 让「点自己正在看的面板」变成「面板消失」，用户读作丢失。收起只走两条显式通道：
     * 行尾开合图标（workspace-dock-toggle）或面板关闭按钮（workspace-aux-close）。
     * 名字保留 toggleDockTab：六处调用点同行在改，改名纯属漂移。</p>
     */
    function toggleDockTab(id: DockTabId): void {
        openDockTab(id);
    }

    function setActiveDockTab(id: string): void {
        if (options.blankTabs.value.right?.id === id) {
            options.activeBlankId.value = id;
            return;
        }
        if (!isDockTabId(id)) return;
        const container = containerOfDockTab(id);
        const tabs = container === "right" ? scopedRightTabs.value : mainDockTabIds();
        if (!tabs.includes(id)) return;
        options.activeBlankId.value = null;
        // task-129：与 open 走同一条激活路径 —— 激活态的容器槽位与分片落盘只有那一处实现。
        activateDockTab(id, container);
    }

    /**
     * Closing the last tab collapses the dock (ruling: closing the last one rolls it up).
     *
     * PLAN-0626 D26-13: closing the *active* tab activates its **nearest neighbour** (right
     * first, then left) — the browser-tab convention. Falling back to the first tab made
     * "close the 5th of 6" snap the dock back to the far left of the strip.
     */
    function closeDockTab(id: string): void {
        if (options.blankTabs.value.right?.id === id) {
            options.clearBlankTab("right");
            if (scopedRightTabs.value.length === 0) {
                options.layout.value.dockCollapsed = true;
                options.layout.value.dockFocus = false;
            }
            return;
        }
        if (options.blankTabs.value.main?.id === id) {
            options.clearBlankTab("main");
            return;
        }
        const container = isDockTabId(id) ? containerOfDockTab(id) : "right",
            tabs = container === "right" ? scopedRightTabs.value : mainDockTabIds(),
            // An unknown id stays a no-op (the dock renders string-generic ids).
            closingIndex = isDockTabId(id) ? tabs.indexOf(id) : -1,
            remaining = tabs.filter((tab) => tab !== id);
        if (closingIndex < 0) return;
        const nextDockTabs = [...mainDockTabIds(), ...scopedRightTabs.value].filter(
            (tab) => tab !== id,
        );
        // task-129：只清**被关那一栏**的激活态，另一栏的活动页签不受影响（138 的两槽模型）。
        const current: ActiveDockTabs = options.layout.value.activeDockTabs ?? {
            main: null,
            right: null,
        };
        let nextActive: ActiveDockTabs | null = null;
        if (current[container] === id) {
            // 同容器内的近邻（右优先，PLAN-0626 D26-13）：跨栏邻居不算 —— 右栏关掉最后一个页签
            // 不该把主栏的会话页签抬成右栏活动项。
            const siblings = remaining.filter((tab) => containerOfDockTab(tab) === container);
            const passed = tabs
                .slice(0, closingIndex)
                .filter((tab) => containerOfDockTab(tab) === container).length;
            const neighbor = siblings[passed] ?? siblings[passed - 1] ?? null;
            nextActive =
                container === "main"
                    ? { ...current, main: neighbor }
                    : { ...current, right: neighbor };
            commitDockTabs(nextDockTabs);
            options.layout.value.activeDockTabs = nextActive;
            if (container === "main") {
                scopedActiveMainTab.value = neighbor;
            } else {
                scopedActiveRightTab.value = neighbor;
                options.layout.value.activeDockTab = neighbor;
            }
        } else {
            commitDockTabs(nextDockTabs);
        }
        if (nextActive && options.workspaceId() && !options.isMobile()) {
            writeWorkspaceActiveDockTabs(options.workspaceId(), nextActive);
        }
        if (scopedRightTabs.value.length === 0 && options.blankTabs.value.right === null) {
            options.layout.value.dockCollapsed = true;
            options.layout.value.dockFocus = false;
        }
    }

    /**
     * task-1534：按 **view** 打开面板（快捷键通道与选择器共用 `panelTabIdFor` 的同一份 id 规则）。
     *
     * <p>落哪个容器仍由 `openTarget` 这一真源决定（`D-1777`），不在键位层再写一遍容器判断。</p>
     */
    function openPanelByView(view: string): boolean {
        if (options.isMobile()) return false;
        const id = panelTabIdFor(options.layout.value.openTarget, view);
        return id === null ? false : openDockTab(id);
    }

    /**
     * task-1534：装上面板快捷键（`Ctrl+Alt+*`，键位与注册表同源）。
     *
     * <p>与 `Ctrl+Alt+Arrow*`（容器页签行的跨组移动）不重叠 —— 那族键位在注册表里登记为
     * **保留**，面板若去抢会在建表时直接抛错，而不是运行时互相覆盖。</p>
     */
    let uninstallPanelShortcuts: (() => void) | null = null;
    onMounted(() => {
        uninstallPanelShortcuts = installPanelShortcuts(openPanelByView);
    });
    onBeforeUnmount(() => {
        uninstallPanelShortcuts?.();
        uninstallPanelShortcuts = null;
    });

    function openSessionConfigTab(sessionId: string | null): void {
        if (options.isMobile() || sessionId === null || sessionId !== options.sessionId()) return;
        const id = paneTabId("right", SESSION_CONFIG_VIEW, sessionId);
        if (!isDockTabId(id)) return;
        openDockTab(id);
    }

    function persistActiveDockTabs(next: ActiveDockTabs): void {
        options.layout.value.activeDockTabs = next;
        options.layout.value.activeDockTab = next.right;
        scopedActiveMainTab.value =
            next.main !== null && mainDockTabIds().includes(next.main) ? next.main : null;
        scopedActiveRightTab.value =
            next.right !== null && scopedRightTabs.value.includes(next.right) ? next.right : null;
        if (options.workspaceId() && !options.isMobile()) {
            writeWorkspaceActiveDockTabs(options.workspaceId(), next);
        }
    }

    return {
        tabBarContext,
        mainContainerTabs,
        mainDockTabs,
        mainBlankTab,
        mainRowTabs,
        activeMainDockTab,
        activeMainBlank,
        mainContainerActiveId,
        containerNavStatus,
        containerRows,
        onContainerRowKey,
        dockTabs,
        paneDockTabs,
        sessionConfigTabId,
        rightTabsForDock,
        rightContainerTabs,
        filesPanelOpen,
        activateDockTab,
        openDockTab,
        panelChoices,
        choosePanel,
        selectMainTab,
        closeMainTab,
        toggleDockTab,
        setActiveDockTab,
        closeDockTab,
        openPanelByView,
        openSessionConfigTab,
        commitDockTabs,
        persistActiveDockTabs,
    };
}
