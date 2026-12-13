import { onBeforeUnmount, onMounted, ref, watch } from "vue";
import { getActivePinia } from "pinia";
import { useAuthStore } from "../../../../stores/auth";
import {
    clearAllTabWorkspaceViews,
    clearTabWorkspaceViewsForUser,
    patchTabSessionView,
    readCachedTabViewUserId,
    readTabSessionView,
    type TabSessionView,
} from "../../../../composables/useTabWorkspaceView";
import { isDockTabId, type DockTabId } from "../../../../composables/useWorkspaceLayout";
import { useUserLayoutState } from "../../../../composables/useUserLayout";
import { containerOfDockTab } from "./workbenchTabTypes";
import { SESSION_CONFIG_VIEW, paneTabSessionId, paneTabView } from "../../lib/panelTabs";
import { workspaceTabBarState } from "../workspaceTabBarContext";
import { parseWorkTab, workTabIdForSession } from "../../lib/workTabs";
import type {
    ScopedMainTabId,
    SessionRouteTabId,
    WorkbenchTabOptions,
    WorkbenchTabScope,
} from "./workbenchTabTypes";
import { useWorkbenchTabRows } from "./useWorkbenchTabRows";

export { containerOfDockTab } from "./workbenchTabTypes";

export interface StoredSessionRightTabs {
    tabs: DockTabId[];
    activeId: DockTabId | null;
}

/** Test-only reset: clear this browser tab's private workbench views. */
export function __resetWorkbenchTabModelForTests(): void {
    clearAllTabWorkspaceViews();
}

function sameTabs(left: readonly string[], right: readonly string[]): boolean {
    return left.length === right.length && left.every((id, index) => id === right[index]);
}

export interface StoredSessionMainTabs {
    tabs: ScopedMainTabId[];
    activeId: DockTabId | null;
}

export function __getWorkbenchTabModelForTests(
    workspaceId: string,
    sessionId: string,
    userId = readCachedTabViewUserId(),
): { main: StoredSessionMainTabs; right: StoredSessionRightTabs } | null {
    const state = readTabSessionView({
        userId,
        workspaceId,
        sessionId,
    });
    if (!state) return null;
    return {
        main: {
            tabs: [...state.mainTabs] as StoredSessionMainTabs["tabs"],
            activeId: state.activeMainTab,
        },
        right: { tabs: [...state.rightTabs], activeId: state.activeRightTab },
    };
}

export function useWorkbenchTabModel(options: WorkbenchTabOptions) {
    /**
     * 容器内页签行。**数据来自 `WorkspaceTabBar` 的上下文**（路由仍是唯一
     * writer），容器归属只经 `containerOf` 这一处派生；本组件不读 localStorage、不改布局。
     * 挂载时 claim 顶部全局行，卸载时释放 —— 离开工作台的路由不会因此失去页签入口。
     */
    const tabBarContext = workspaceTabBarState();
    const workspaceLayoutState = useUserLayoutState({
        scope: () => ({ kind: "workspace", workspaceId: options.workspaceId() }),
    });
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
    }

    let scopeUserId = readCachedTabViewUserId();
    let canPersistTabView = true;
    const authStore = getActivePinia() ? useAuthStore() : null;

    function sessionViewForStore(): TabSessionView {
        return {
            mainTabs: [...scopedMainTabs.value],
            activeMainTab: scopedActiveMainTab.value,
            rightTabs: [...scopedRightTabs.value],
            activeRightTab: scopedActiveRightTab.value,
            treeCollapsed: options.layout.value.treeCollapsed,
            dockCollapsed: options.layout.value.dockCollapsed,
            dockFocus: options.layout.value.dockFocus,
            activeColumn: options.layout.value.activeColumn,
            openTarget: options.layout.value.openTarget,
        };
    }

    function persistSessionScope(
        workspaceId = scopeWorkspaceId,
        sessionId = scopeSessionId,
        userId = scopeUserId,
    ): void {
        if (!canPersistTabView || !workspaceId || !sessionId || !userId) return;
        patchTabSessionView({ userId, workspaceId, sessionId }, sessionViewForStore());
    }

    /**
     * First open in a workspace: the geometry defaults still carry the
     * right-rail seed (files + monitor) while no session has persisted a rail yet.
     * That seed belongs to the first session only; once the rail reaches zero tabs
     * it must stay zero, not be resurrected from the workspace snapshot.
     */
    let rightSeedConsumed = false;
    /** Tabs of this session were restored from the session-scoped store, not the workspace seed. */
    let rightScopePersisted = false;
    let rightScopeProjectionGuard: DockTabId[] | null = null;

    /**
     * 主区与右栏都属于当前会话。切换会话时两套页签和活动项一起切换；
     * workspace 键只接收当前会话的投影，不反过来充当另一个会话的 fallback。
     */
    watch(
        () =>
            [options.workspaceId(), options.sessionId(), workspaceLayoutState.ready.value] as const,
        ([workspaceId, sessionId, layoutReady]) => {
            // CP geometry is the durable base; the tab-private view is restored after
            // it resolves. The workbench shell already renders a loading surface until
            // this point, so users never see the default layout flash first.
            if (!layoutReady) return;
            const previousWorkspaceId = scopeWorkspaceId;
            const previousSessionId = scopeSessionId;
            if (previousWorkspaceId && previousSessionId) {
                persistSessionScope(previousWorkspaceId, previousSessionId);
            }

            scopeWorkspaceId = workspaceId;
            scopeSessionId = sessionId;
            scopeUserId = readCachedTabViewUserId();
            canPersistTabView = true;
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

            const stored = readTabSessionView({
                userId: scopeUserId,
                workspaceId,
                sessionId,
            });
            if (stored) {
                options.layout.value.treeCollapsed = stored.treeCollapsed;
                options.layout.value.dockCollapsed = stored.dockCollapsed;
                options.layout.value.dockFocus = stored.dockFocus;
                options.layout.value.activeColumn = stored.activeColumn;
                options.layout.value.openTarget = stored.openTarget;
            }
            const chatTab = workTabIdForSession(sessionId, "chat");
            const restoredMain = (stored?.mainTabs.slice() ?? []) as ScopedMainTabId[];
            if (!restoredMain.includes(chatTab)) restoredMain.unshift(chatTab);
            scopedMainTabs.value = restoredMain;
            scopedActiveMainTab.value = stored?.activeMainTab ?? null;

            // The right rail belongs to one session. `xihe-layout-ws:<workspace>`
            // only stores layout geometry + the current session's projection; it is not a
            // seed for every session: replaying it would put A's tabs into B on reload.
            // The only seed is the first session opened by this mount; the workspace
            // writer strips right-rail tabs after that, so later sessions cannot replay it.
            const seededTabs =
                !rightSeedConsumed && stored === null
                    ? options.layout.value.dockTabs.filter(
                          (id: DockTabId) =>
                              containerOfDockTab(id) === "right" && paneTabView(id) === null,
                      )
                    : [];
            rightSeedConsumed = true;
            // A seeded first-run rail is a legitimate session projection too: once
            // written to the session store it must no longer be re-read from a
            // workspace snapshot carrying a different session.
            rightScopePersisted = true;
            scopedRightTabs.value = stored?.rightTabs ?? seededTabs;
            scopedActiveRightTab.value = stored?.activeRightTab ?? scopedRightTabs.value[0] ?? null;
            applySessionScopeToLayout();
            if (!stored) {
                persistSessionScope(workspaceId, sessionId);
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
                const rightInLayout = tabs.filter(
                    (id: DockTabId) => containerOfDockTab(id) === "right",
                );
                if (sameTabs(rightInLayout, guarded)) return;
            }
            const next = tabs.filter(
                (id: DockTabId) =>
                    containerOfDockTab(id) === "right" &&
                    (paneTabView(id) !== SESSION_CONFIG_VIEW ||
                        paneTabSessionId(id) === scopeSessionId),
            );
            // After a session scope is established, the session store is the
            // right-rail authority. Only a workspace payload with no session store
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
        [
            scopedMainTabs,
            scopedActiveMainTab,
            scopedRightTabs,
            scopedActiveRightTab,
            () => options.layout.value.treeCollapsed,
            () => options.layout.value.dockCollapsed,
            () => options.layout.value.dockFocus,
            () => options.layout.value.activeColumn,
            () => options.layout.value.openTarget,
        ],
        () => {
            if (!scopeWorkspaceId || !scopeSessionId) return;
            persistSessionScope();
            rightScopePersisted = true;
        },
        { deep: true, flush: "sync" },
    );

    if (authStore) {
        watch(
            () => authStore.user?.id ?? "",
            (nextUserId) => {
                const next = nextUserId.trim() || readCachedTabViewUserId();
                if (next === scopeUserId) return;
                const previous = scopeUserId;
                scopeUserId = nextUserId.trim();
                canPersistTabView = false;
                if (previous) clearTabWorkspaceViewsForUser(previous);
                scopedMainTabs.value = [];
                scopedActiveMainTab.value = null;
                scopedRightTabs.value = [];
                scopedActiveRightTab.value = null;
            },
            { flush: "sync" },
        );
    }

    onBeforeUnmount(() => {
        persistSessionScope();
    });

    const scope: WorkbenchTabScope = {
        tabBarContext,
        scopedMainTabs,
        scopedActiveMainTab,
        scopedRightTabs,
        scopedActiveRightTab,
        routeTabsFrom,
        mainDockTabIds,
        commitDockTabs,
    };
    const rows = useWorkbenchTabRows(options, scope);
    return { tabBarContext, commitDockTabs, ...rows };
}
