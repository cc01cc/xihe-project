import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import type { ContainerId } from "../../lib/containers";
import { SESSION_CONFIG_VIEW, paneTabId, paneTabSessionId, paneTabView } from "../../lib/panelTabs";
import {
    resolveMoveKey,
    resolveNavKey,
    rowsForMode,
    type ContainerRow,
    type ContainerRowKeyPayload,
} from "../../lib/containerTabNav";
import { installPanelShortcuts } from "../../composables/usePanelShortcuts";
import { dockTabLabelWithObject, type DockTab } from "../workspaceDockTabs";
import { toast } from "vue-sonner";
import { closeWorkspaceTab, selectWorkspaceTab } from "../workspaceTabBarContext";
import {
    canOpenPaneTab,
    isDockTabId,
    type ActiveDockTabs,
    type DockTabId,
} from "../../../../composables/useWorkspaceLayout";
import {
    containerOfDockTab,
    type SessionRouteTabId,
    type WorkbenchTabOptions,
    type WorkbenchTabScope,
} from "./workbenchTabTypes";
import {
    choosePanelFor,
    panelChoicesFor,
    panelTabIdFor as panelTabIdForIn,
    type PanelChoiceContext,
} from "./workbenchPanelChoices";

/**
 * 页签行投影与页签动作（容器行 / dock 行 / 面板菜单 / 开关页签）。
 *
 * <p>会话作用域与持久化留在 `useWorkbenchTabModel`；这里只读它的 ref 与两个投影函数，
 * 不持有第二份状态 —— 所以「路由仍是唯一 writer」这条不变。</p>
 */
export function useWorkbenchTabRows(options: WorkbenchTabOptions, scope: WorkbenchTabScope) {
    const {
        tabBarContext,
        scopedMainTabs,
        scopedActiveMainTab,
        scopedRightTabs,
        scopedActiveRightTab,
        routeTabsFrom,
        mainDockTabIds,
        commitDockTabs,
    } = scope;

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
        // 右栏行页签 testid 沿用既有 dock-tab-* 契约（66+ 消费点，不得改名），
        // 所以在行内按 data-tab-id 找；main 行仍走 workspace-container-tab-<container>-<id>。
        // **选择器必须落在页签本体上**。`data-tab-id` 与 `role="tab"`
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

    /** 右栏容器只渲染属于右栏的页签；持久化数组同时存在 main 与 right。 */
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

    /** 当前会话的会话配置页签 id；落在右栏，无会话时返回 null。 */
    const sessionConfigTabId = computed<DockTabId | null>(() => {
        const id = paneTabId("right", SESSION_CONFIG_VIEW, options.sessionId());
        return isDockTabId(id) ? id : null;
    });

    /**
     * 右栏容器行页签 = dock 页签（含 files 树面板）。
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

    /** files（目录树）面板开没开：树是右栏的一个 dock 页签。 */
    const filesPanelOpen = computed(() => scopedRightTabs.value.includes("files"));

    /**
     * 右栏行渲染与否（F6 的可遍历行必须真的渲染了，containerTabNav 的约定）。
     *
     * <p>折叠 `treeCollapsed` 不移走整行 ——
     * 行是否存在只由 `dockOpen` 决定。</p>
     */
    const rightRowRendered = computed(() => options.dockOpen.value && options.rightVisible.value);

    /** 渲染出来的容器行，顺序 = 渲染顺序；行集合 = {main, right}。 */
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
            // 单行/没有行 ⇒ 什么都不做、也**不 preventDefault**（不夺走浏览器级 F6）。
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

    /** 让页签成为所在容器的活动页签；只改内存态，持久化另有一层。 */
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
    }

    /**
     * 打开（或聚焦）一个 dock 页签。
     *
     * <p>返回「有没有真的打开」：额度满而被拒 ⇒ `false`，调用方据此决定要不要吞掉按键
     * （快捷键：没打开就 `preventDefault` 等于把键抢走做一次 no-op）。</p>
     */
    function openDockTab(id: DockTabId): boolean {
        // 任何不在 `DockTabId` 值域内的 id 调用（持久化载荷回放、exposed
        // 手写调用）都不许把页签塞回页签行 —— 值域校验是这条红线的唯一落点。
        if (!isDockTabId(id)) return false;
        const container = containerOfDockTab(id);
        const boundSessionId = paneTabSessionId(id);
        if (container === "right" && !options.sessionId()) return false;
        if (boundSessionId !== null && boundSessionId !== options.sessionId()) return false;
        const tabs = container === "right" ? scopedRightTabs.value : mainDockTabIds();
        if (!tabs.includes(id)) {
            // The cap is a visible refusal, never a silent no-op.
            // 额度**按容器**记（main 8 / right 6）—— 右栏开满不该吃掉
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
    const panelCtx = (): PanelChoiceContext => ({
        t: options.t,
        sessionId: () => options.sessionId(),
        sessionConfigTabId: () => sessionConfigTabId.value,
        clearBlankTab: (container) => options.clearBlankTab(container),
        openDockTab: (id) => openDockTab(id),
    });
    const panelChoices = panelChoicesFor(panelCtx());
    const panelTabIdFor = (container: ContainerId, view: string) =>
        panelTabIdForIn(panelCtx(), container, view);
    const choosePanel = (container: ContainerId, view: string) => {
        choosePanelFor(panelCtx(), container, view);
    };
    function clearMainDockActive(): void {
        const current = options.layout.value.activeDockTabs ?? { main: null, right: null };
        if (current.main === null) return;
        const next: ActiveDockTabs = { ...current, main: null };
        options.layout.value.activeDockTabs = next;
        scopedActiveMainTab.value = null;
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
     * 工具带面板簇的切换语义。
     *
     * <p>点**已激活**的面板图标必须只是聚焦它，**不能把整列收起来** ——
     * 否则「点自己正在看的面板」会变成「面板消失」，用户读作丢失。收起只走两条显式通道：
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
        // 与 open 走同一条激活路径 —— 激活态的容器槽位与分片落盘只有那一处实现。
        activateDockTab(id, container);
    }

    /**
     * Closing the last tab collapses the dock (ruling: closing the last one rolls it up).
     *
     * Closing the *active* tab activates its **nearest neighbour** (right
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
        // 只清**被关那一栏**的激活态，另一栏的活动页签不受影响（两槽模型）。
        const current: ActiveDockTabs = options.layout.value.activeDockTabs ?? {
            main: null,
            right: null,
        };
        let nextActive: ActiveDockTabs | null = null;
        if (current[container] === id) {
            // 同容器内的近邻（右优先）：跨栏邻居不算 —— 右栏关掉最后一个页签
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
        if (scopedRightTabs.value.length === 0 && options.blankTabs.value.right === null) {
            options.layout.value.dockCollapsed = true;
            options.layout.value.dockFocus = false;
        }
    }

    /**
     * 按 **view** 打开面板（快捷键通道与选择器共用 `panelTabIdFor` 的同一份 id 规则）。
     *
     * <p>落哪个容器仍由 `openTarget` 这一真源决定，不在键位层再写一遍容器判断。</p>
     */
    function openPanelByView(view: string): boolean {
        if (options.isMobile()) return false;
        const id = panelTabIdFor(options.layout.value.openTarget, view);
        return id === null ? false : openDockTab(id);
    }

    /**
     * 装上面板快捷键（`Ctrl+Alt+*`，键位与注册表同源）。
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
    }

    return {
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
        persistActiveDockTabs,
    };
}
