import { computed, onBeforeUnmount, onMounted, ref, type Ref } from "vue";
import { toast } from "vue-sonner";
import {
    DOCK_TAB_IDS,
    canOpenPaneTab,
    isDockTabId,
    writeWorkspaceActiveDockTabs,
    type ActiveDockTabs,
    type DockTabId,
    type WorkspaceLayoutState,
} from "../../../../composables/useWorkspaceLayout";
import { containerOf, type ContainerId } from "../../lib/containers";
import {
    SESSION_CONFIG_VIEW,
    isPaneView,
    paneTabContainer,
    paneTabId,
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

    /** 文件树容器只承载文件树本身（A2 预设两组：左树 / 中内容）。 */
    const treeContainerTabs = computed(() => [
        { id: "tree", label: options.t("workspace.containerTree"), closable: false },
    ]);

    const mainContainerTabs = computed(() =>
        tabBarContext.tabs.value
            .filter((tab) => containerOf(tab.id) === "main")
            .map((tab) => ({ id: tab.id, label: tab.label, closable: tab.closable })),
    );
    const mainDockTabs = computed<DockTab[]>(() =>
        options.layout.value.dockTabs
            .filter((id) => containerOfDockTab(id) === "main")
            .map((id) => ({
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
        return activeMainDockTab.value ?? tabBarContext.activeId.value;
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
        options.layout.value.dockTabs
            .filter((id) => containerOfDockTab(id) === "right")
            .map((id) => ({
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
    const filesPanelOpen = computed(() => options.layout.value.dockTabs.includes("files"));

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
        if (container === "right") {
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
        const tabs = options.layout.value.dockTabs;
        const container = containerOfDockTab(id);
        if (!tabs.includes(id)) {
            // PLAN-0626 D26-06: the cap is a visible refusal, never a silent no-op.
            // task-129：额度**按容器**记（138 的 `capFor`：main 8 / right 6）—— 右栏开满不该吃掉
            // 主栏额度，主栏页签也不该把右栏挤没。右栏口径与旧的全局 6 相同（裸 id 恒右栏）。
            const used = tabs.filter((tab) => containerOfDockTab(tab) === container).length;
            if (!canOpenPaneTab(container, used)) {
                toast.warning(options.t("workspace.dockTabsFull"));
                return false;
            }
            options.layout.value.dockTabs = [...tabs, id];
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
        if (view === SESSION_CONFIG_VIEW) {
            if (!options.sessionId()) return null;
            const configId = paneTabId(container, SESSION_CONFIG_VIEW, options.sessionId());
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
        options.activeBlankId.value = null;
        clearMainDockActive();
        selectWorkspaceTab(id);
    }

    function closeMainTab(id: string): void {
        if (options.blankTabs.value.main?.id === id) {
            options.clearBlankTab("main");
            return;
        }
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
        if (!isDockTabId(id) || !options.layout.value.dockTabs.includes(id)) return;
        options.activeBlankId.value = null;
        // task-129：与 open 走同一条激活路径 —— 激活态的容器槽位与分片落盘只有那一处实现。
        activateDockTab(id, containerOfDockTab(id));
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
            if (options.layout.value.dockTabs.length === 0) {
                options.layout.value.dockCollapsed = true;
                options.layout.value.dockFocus = false;
            }
            return;
        }
        if (options.blankTabs.value.main?.id === id) {
            options.clearBlankTab("main");
            return;
        }
        const tabs = options.layout.value.dockTabs,
            // An unknown id stays a no-op (the dock renders string-generic ids).
            closingIndex = isDockTabId(id) ? tabs.indexOf(id) : -1,
            remaining = tabs.filter((tab) => tab !== id);
        if (closingIndex < 0) return;
        const closed = tabs[closingIndex],
            container = containerOfDockTab(closed);
        options.layout.value.dockTabs = remaining;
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
            options.layout.value.activeDockTabs = nextActive;
            if (container === "right") options.layout.value.activeDockTab = neighbor;
        }
        if (nextActive && options.workspaceId() && !options.isMobile()) {
            writeWorkspaceActiveDockTabs(options.workspaceId(), nextActive);
        }
        if (remaining.length === 0 && options.blankTabs.value.right === null) {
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

    /** 面板 id → 已本地化标题，喂给 dockview 壳（壳本身不新增 i18n 键）。 */
    const dockPanelLabels = computed(() =>
        Object.fromEntries(dockTabs.value.map((tab) => [tab.id, tab.label])),
    );

    const treeOpen = ref(true);
    function closeTreePanel(): void {
        treeOpen.value = false;
    }

    /** 「+」菜单重开：target 由**被点击的组头**决定（中栏组 / dock 组），见壳组件判据③。 */
    function reopenPanel(payload: { id: string; target: "center" | "dock" }): void {
        if (payload.id === "tree") {
            treeOpen.value = true;
            return;
        }
        if (isDockTabId(payload.id)) openDockTab(payload.id);
    }

    function openSessionConfigTab(sessionId: string | null): void {
        if (options.isMobile()) return;
        const id = paneTabId("right", SESSION_CONFIG_VIEW, sessionId);
        if (!isDockTabId(id)) return;
        openDockTab(id);
    }

    function persistActiveDockTabs(next: ActiveDockTabs): void {
        options.layout.value.activeDockTabs = next;
        options.layout.value.activeDockTab = next.right;
        if (options.workspaceId() && !options.isMobile()) {
            writeWorkspaceActiveDockTabs(options.workspaceId(), next);
        }
    }

    return {
        tabBarContext,
        treeContainerTabs,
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
        dockPanelLabels,
        treeOpen,
        closeTreePanel,
        reopenPanel,
        openSessionConfigTab,
        persistActiveDockTabs,
    };
}
