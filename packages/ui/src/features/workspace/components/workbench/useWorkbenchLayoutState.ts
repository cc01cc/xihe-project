import { computed, inject, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { useWindowSize } from "@vueuse/core";
import { toast } from "vue-sonner";
import {
    MAIN_MIN_WIDTH,
    DOCK_WIDTH_ABSOLUTE_MAX,
    WORKSPACE_LAYOUT_KEY,
    clampDockWidth,
    clampTreeWidth,
    defaultWorkspaceLayout,
    defaultWorkspaceLayoutForViewport,
    type WorkspaceLayoutState,
} from "../../../../composables/useWorkspaceLayout";
import {
    visibleContainers,
    type ActiveColumn,
    type ContainerId,
    type ContainerMode,
} from "../../lib/containers";
import { useWorkbenchDockGeometry } from "../useWorkbenchDockGeometry";
import { useUserLayoutState } from "../../../../composables/useUserLayout";

interface WorkbenchLayoutOptions {
    workspaceId: () => string;
    isMobile: () => boolean;
    useDockview: () => boolean | undefined;
    ws: {
        resetWorkspaceScoped: () => void;
        loadTree: () => Promise<void> | void;
    };
    t: (key: string) => string;
}

export interface BlankDockTab {
    id: string;
    container: ContainerId;
}

/**
 * task-1867: runtime-only workbench state (collapse/focus/tabs) stays in memory for the
 * browser tab. It is intentionally not sent to CP or localStorage; task-1868 gives it a
 * per-browser-tab durable store.
 */
const RUNTIME_WORKSPACE_LAYOUTS = new Map<string, WorkspaceLayoutState>();

export function __setWorkspaceRuntimeLayoutForTests(
    workspaceId: string,
    patch: Partial<WorkspaceLayoutState>,
): void {
    RUNTIME_WORKSPACE_LAYOUTS.set(workspaceId, {
        ...defaultWorkspaceLayout(),
        ...patch,
    });
}

export function __resetWorkspaceRuntimeLayoutForTests(): void {
    RUNTIME_WORKSPACE_LAYOUTS.clear();
}

export function __getWorkspaceRuntimeLayoutForTests(
    workspaceId: string,
): WorkspaceLayoutState | null {
    const state = RUNTIME_WORKSPACE_LAYOUTS.get(workspaceId);
    if (!state) return null;
    return {
        ...state,
        dockTabs: [...state.dockTabs],
        openTabs: [...state.openTabs],
        activeDockTabs: state.activeDockTabs ? { ...state.activeDockTabs } : undefined,
    };
}

/**
 * PLAN-0582 S2: the workspace workbench skeleton. It owns the workspace-scoped
 * layout state (file tree collapse + right dock tabs/active/width/collapsed) and
 * renders the two containers (main + right; D-1777/D-1778, task-65 A 段); `WorkspaceView` stays a data-assembly layer.
 *
 * Invariants:
 * - one writer: this composable is the only place that mutates the per-workspace
 *   geometry and persists it through CP `user_layout_preferences`;
 * - dock state is per workspace and survives session switches (ruling: switching
 *   sessions no longer resets the auxiliary panel);
 * - the dock is closed by default and never takes flex space below 1800px
 *   (see `WorkspaceDock`); the file tree yields first, then the nav panel.
 */
export function useWorkbenchLayoutState(options: WorkbenchLayoutOptions) {
    const { width: viewportWidth } = useWindowSize();

    /**
     * P1-1 (S2 audit): a workspace that has no stored layout yet opens `monitor` by
     * default on wide screens (≥1800); once the user collapses or switches, the
     * persisted state wins and this default never overrides it again.
     */
    function initialLayout(workspaceId: string): WorkspaceLayoutState {
        if (!workspaceId) return defaultWorkspaceLayout();
        const runtime = RUNTIME_WORKSPACE_LAYOUTS.get(workspaceId);
        if (runtime) return { ...runtime };
        // "≥1800 opens the monitor" is a **first-run** policy: it only applies while no
        // geometry is stored. S3b P1-1 (audit): there is deliberately no dismissal latch
        // — a stored `dockCollapsed` is already the user's own choice, and a latch would
        // keep overriding an explicit re-open on every reload.
        return defaultWorkspaceLayoutForViewport(viewportWidth.value);
    }

    const layout = ref<WorkspaceLayoutState>(initialLayout(options.workspaceId()));
    const workspaceLayoutState = useUserLayoutState({
        scope: () => ({ kind: "workspace", workspaceId: options.workspaceId() }),
    });
    const workspaceLayoutReady = computed(() => workspaceLayoutState.ready.value);

    watch(
        layout,
        (value) => {
            if (!options.workspaceId() || options.isMobile()) return;
            RUNTIME_WORKSPACE_LAYOUTS.set(options.workspaceId(), {
                ...value,
                dockTabs: [...value.dockTabs],
                openTabs: [...value.openTabs],
            });
        },
        { deep: true },
    );

    watch(
        () => workspaceLayoutState.values.value,
        (values) => {
            if (!values) return;
            if (values.treeWidth !== null)
                layout.value.treeWidth = clampTreeWidth(values.treeWidth);
            if (values.dockWidth !== null) {
                layout.value.dockWidth = clampDockWidth(values.dockWidth, DOCK_WIDTH_ABSOLUTE_MAX);
            }
        },
        { immediate: true },
    );

    if (typeof window !== "undefined") {
        const flushOnPagehide = (): void => {
            void workspaceLayoutState.saveNow();
        };
        const flushOnHidden = (): void => {
            if (document.visibilityState === "hidden") void workspaceLayoutState.saveNow();
        };
        window.addEventListener("pagehide", flushOnPagehide);
        document.addEventListener("visibilitychange", flushOnHidden);
        onBeforeUnmount(() => {
            window.removeEventListener("pagehide", flushOnPagehide);
            document.removeEventListener("visibilitychange", flushOnHidden);
        });
    }
    onBeforeUnmount(() => {
        void workspaceLayoutState.saveNow();
    });

    const blankTabs = ref<Record<ContainerId, BlankDockTab | null>>({
            main: null,
            right: null,
        }),
        activeBlankId = ref<string | null>(null);
    let blankSeq = 0;

    // Switching workspace swaps the whole per-workspace set (V11: "切 workspace 换一套").
    watch(
        () => options.workspaceId(),
        (workspaceId) => {
            void workspaceLayoutState.reload();
            layout.value = initialLayout(workspaceId);
            blankTabs.value = { main: null, right: null };
            activeBlankId.value = null;
            // P0-1/P1-2 (S2 audit): never carry open file buffers or a stale tree
            // across workspaces. S3a audit P0: this reset must run on mobile too — the
            // mobile sheet renders the tree and the editor, so skipping it would save
            // workspace A's buffer into workspace B. Only the tree prefetch is
            // desktop-only (the mobile sheet loads the tree on demand).
            options.ws.resetWorkspaceScoped();
            if (options.isMobile()) return;
            void options.ws.loadTree();
        },
    );
    const dockOpen = computed(() => !layout.value.dockCollapsed);
    const activeDockTab = computed(() =>
        blankTabs.value.right?.id === activeBlankId.value
            ? activeBlankId.value
            : layout.value.activeDockTab,
    );

    function createBlankTab(container: ContainerId): void {
        let blank = blankTabs.value[container];
        if (!blank) {
            blank = { id: `blank:${container}:${++blankSeq}`, container };
            blankTabs.value = { ...blankTabs.value, [container]: blank };
        }
        activeBlankId.value = blank.id;
        if (container === "right") {
            layout.value.dockCollapsed = false;
            revealRightColumn();
        }
    }

    function clearBlankTab(container: ContainerId): boolean {
        const blank = blankTabs.value[container];
        if (!blank) return false;
        blankTabs.value = { ...blankTabs.value, [container]: null };
        if (activeBlankId.value === blank.id) activeBlankId.value = null;
        return true;
    }

    const codeOpen = computed(() => dockOpen.value && activeDockTab.value === "code");
    const changesOpen = computed(() => dockOpen.value && activeDockTab.value === "changes");
    const monitorOpen = computed(() => dockOpen.value && activeDockTab.value === "monitor");
    /** PLAN-0623 U1：参与者面板与 monitor 同构（按会话挂载），tab 默认不打开。 */
    const membersOpen = computed(() => dockOpen.value && activeDockTab.value === "members");
    /** PLAN-0659 T1.4：委派 DAG 面板（同样按会话挂载，tab 默认不打开）。 */
    const delegationOpen = computed(() => dockOpen.value && activeDockTab.value === "delegation");

    /**
     * task-174 / `D-1545`：**形态只决定看得见哪一栏**，不改归属。
     *
     * <p>`single` 只在移动壳（`isMobile`）成立。桌面窄屏**不再**切单栏 —— `D-1829`（条目 58B，
     * 用户 2026-11-18 裁定）废掉了 task-94 S2 的桌面单栏出口：主列允许破 640，右栏恒为行内列
     * （禁浮窗优先于 640 底线，关 dock 会让 pinned 静默失效）。桌面形态下 `visibleContainers`
     * 返回全部 ⇒ 两栏恒渲染。</p>
     */
    const containerMode = computed<ContainerMode>(() =>
        options.isMobile() ? "single" : "desktop",
    );

    /**
     * task-94 S4 修正（Lead 2026-11-17 20:10 评审）：**「收起后必须看得见东西」是状态约束，不是动作副作用**。
     *
     * <p>上一版把它写成 `collapseDock()` 里的一行 `activeColumn = "main"`，于是每个不走
     * `collapseDock()` 的收起路径都漏一次 —— 评审当天就有两处（`toggleDockTab` 的「再按一次活动页签」、
     * `closeDockTab` 的「关掉最后一个页签」）。症状是**白屏**：单栏 + 当前栏是 right + 右栏因
     * `dockOpen=false` 不渲染，而中栏又被 `visibleContainers` 判成不可见 ⇒ 整行只剩顶部切换器。</p>
     *
     * <p>改成派生后只有一个判定点，未来新增的收起路径**自动被覆盖**；且用户的栏偏好不再被抹掉
     * （收起 → 显示中栏；重开右栏 ⇒ 回到右栏，而不是每次都重置成 main）。</p>
     */
    const effectiveActiveColumn = computed<ActiveColumn>(() =>
        containerMode.value === "single" && !dockOpen.value && layout.value.activeColumn === "right"
            ? "main"
            : layout.value.activeColumn,
    );
    const visibleColumns = computed<readonly ContainerId[]>(() =>
        visibleContainers(containerMode.value, effectiveActiveColumn.value),
    );
    const mainVisible = computed(() => visibleColumns.value.includes("main"));
    const rightVisible = computed(() => visibleColumns.value.includes("right"));

    /** 窄屏切换当前显示哪一栏（运行态，属于 task-1868 的标签页私有视图）。 */
    function setActiveColumn(value: ActiveColumn): void {
        layout.value.activeColumn = value;
    }

    /**
     * S5-W2: the squeeze itself is owned by `useWorkspaceLayout` (single geometry
     * truth: it knows the viewport, the rail/panel offset and therefore whether the
     * navigation panel has to yield). This component only publishes the workbench-side
     * demand and reads the result back. When no layout provider exists (isolated unit
     * tests), it falls back to the same pure function with no nav panel to yield.
     */
    const layoutOwner = inject(WORKSPACE_LAYOUT_KEY, null);

    /**
     * task-504（A 步，D-1413 同族）：把**实测**工作台行宽喂给挤压模型。
     *
     * 起因：模型原来自己算 `viewportWidth − (rail + navPanel)`，1024 档算 728（⇒ 认为 main 688 ≥ 640，
     * 不让位），而 DOM 里 main 只有 621（⇒ 本该让位）。差 ~67px 来自「viewport ≠ body」与工作台外壳 gutter。
     * 判据：模型输入必须是**实物量**（这个元素的 rect），派生量只能在没有 DOM 时兜底。
     */
    const workbenchRootRef = ref<HTMLElement | null>(null);
    /**
     * task-504：喂给模型的不是「工作台宽」，而是**外壳开销**（body 内容 − 导航 − 工作台）。
     * 工作台宽依赖导航宽、导航宽又是模型输出 ⇒ 直接喂会振荡（实测等稳定 20s 超时）；开销与导航宽无关。
     */
    const chromeOverheadMeasured = ref(0);
    /** task-1513：工作台行宽实测值 —— 右栏上限用它减去中栏 320，避免派生值把边框算漏。 */
    const workbenchWidthMeasured = ref(0);
    let workbenchResizeObserver: ResizeObserver | null = null;

    function observeWorkbenchWidth(): void {
        const el = workbenchRootRef.value;
        if (!el || typeof ResizeObserver === "undefined") return;
        workbenchResizeObserver?.disconnect();
        const sync = (): void => {
            const sidebar = document.querySelector('[data-testid="sidebar"]');
            const bodyWidth = document.body.clientWidth;
            const sidebarWidth = sidebar ? sidebar.getBoundingClientRect().width : 0;
            const workbenchWidth = el.getBoundingClientRect().width;
            workbenchWidthMeasured.value = workbenchWidth;
            const overhead = bodyWidth - sidebarWidth - workbenchWidth;
            // 合理性夹取：这里是「全局 rail + 滚动条 + 外壳 gutter」——`sidebar` 只量工作台自己的
            // 导航面板，全局条在它外侧。task-1513 起 rail 可到 280px，因此上限放到 400；
            // 越界说明还没量全，宁可退回旧口径。
            chromeOverheadMeasured.value =
                overhead > 0 && overhead < 400 ? Math.round(overhead) : 0;
        };
        sync();
        workbenchResizeObserver = new ResizeObserver(sync);
        workbenchResizeObserver.observe(el);
    }

    watch(workbenchRootRef, (el) => {
        if (el) observeWorkbenchWidth();
    });
    onMounted(observeWorkbenchWidth);
    onBeforeUnmount(() => {
        workbenchResizeObserver?.disconnect();
        workbenchResizeObserver = null;
    });

    /**
     * task-158 的 demand 发布 + task-1478 的容器上限求值都在
     * `useWorkbenchDockGeometry` 内（聚焦态与常态同一份 demand）。
     */
    const { dockFocus, dockWidthMax, effectiveDockWidth, fallbackSqueeze } =
        useWorkbenchDockGeometry({
            storedDockWidth: () => layout.value.dockWidth,
            storedDockFocus: () => layout.value.dockFocus,
            dockOpen,
            chromeOverheadMeasured,
            workbenchWidthMeasured,
            viewportWidth,
            layoutOwner,
        });

    /**
     * D-1829（条目 58B）：**破 640 底线判定**。桌面形态 + 右栏开着 + 会话列让尽之后主列仍 <640
     * ⇒ 两栏保持同行、主列就破底线（模型原样返回 <640 的 `mainWidth`，无第二出口）。本 computed
     * 只负责一件事：第一次出现这种情况时给**一次性提示**（已给过则不再提示 —— 刷新/重开也不提示，
     * 标记落 CP 的 `mainFloorHintShown`。提示用 `toast.info`，不给警告色：这不是错误，
     * 是用户裁定的可接受形态。</p>
     */
    const squeezeResult = computed(() => layoutOwner?.squeeze.value ?? fallbackSqueeze.value);
    const mainBelowFloor = computed(
        () =>
            !options.isMobile() && dockOpen.value && squeezeResult.value.mainWidth < MAIN_MIN_WIDTH,
    );
    // immediate：应用**加载时就已经破线**（窄窗直接刷新进来）同样要给这一次提示 ——
    // 「首次」指本账号第一次遇到破线，不是「第一次从破线状态翻进去」。
    watch(
        mainBelowFloor,
        (below) => {
            if (!below) return;
            const owner = layoutOwner;
            if (owner?.globalLayout.values.value?.mainFloorHintShown) return;
            if (owner) {
                owner.globalLayout.preview({
                    expectedRevision: owner.globalLayout.revision.value,
                    mainFloorHintShown: true,
                });
            }
            toast.info(options.t("workspace.mainFloorHint"));
        },
        { immediate: true },
    );

    /** 折叠只跟用户的持久值（S2：树不再进挤压模型，也没有窄屏自动折叠）。 */
    const effectiveTreeCollapsed = computed(() => layout.value.treeCollapsed);

    const treeWidth = computed(() => layout.value.treeWidth);

    function setTreeWidth(width: number): void {
        layout.value.treeWidth = clampTreeWidth(width);
        workspaceLayoutState.preview({
            expectedRevision: workspaceLayoutState.revision.value,
            treeWidth: layout.value.treeWidth,
        });
    }

    /**
     * task-369 S1（D-1222）：dockview 壳开关。默认 false ⇒ 产品路径与两条既有判据
     * （`bl576` 的 `[data-panel-group]`、`task353` 的 `workspace-center` 祖先链）都不受影响；
     * 打开后才走「一个实例横跨中栏+右栏、树是可关可重开的面板」的模型。
     */
    const dockviewEnabled = computed(
        () =>
            options.useDockview() === true ||
            (globalThis as { __xhUseDockview?: boolean }).__xhUseDockview === true,
    );

    /**
     * 折叠 = 这个面板收起来（不是把右栏还给主列，也不是关掉 files 页签）。
     * task-94 S2：窄屏自动折叠的启发式退场 —— 窄屏腾空间现在由单栏切换做，折叠只跟用户点的那一下。
     */
    function toggleTree(): void {
        layout.value.treeCollapsed = !layout.value.treeCollapsed;
    }

    /**
     * task-94 S4（`D-1545`）：单栏形态下「右栏可见」= 当前那一栏就是右栏。
     *
     * <p>没有这一步，窄屏点工具栏上的 files/code 会**什么都不发生**（右栏是渲染了，但被单栏规则挡在
     * 视口外）—— 那正是本卡要治的「按了没反应」。所以凡是「用户要右栏」的动作，都先把活跃栏切过去。</p>
     */
    function revealRightColumn(): void {
        if (containerMode.value === "single") layout.value.activeColumn = "right";
    }

    /** Collapse keeps the tab set and the width: collapse and width are independent. */
    function collapseDock(): void {
        // Collapsing is itself the stored truth: `initialLayout` only applies the
        // "≥1800 opens the monitor" default while no geometry exists (S3b P1-1).
        layout.value.dockCollapsed = true;
        // 单栏下「收起后看得见中栏」由 *effectiveActiveColumn* 派生兜住（见该 computed 的注释）——
        // 这里**不写** activeColumn，用户的栏偏好要留着：重开右栏就回到右栏。
        // D26-05/D26-04: collapsing the dock also leaves focus — one action, never a
        // half state where "focused" survives a hidden panel.
        layout.value.dockFocus = false;
    }

    /**
     * PLAN-0626 D26-04: expand/restore the dock across the whole workbench row.
     * Orthogonal to pinned/floating and to the width: both keep their values and simply
     * become visible again on restore.
     */
    function toggleDockFocus(): void {
        if (!dockOpen.value) return;
        // task-94 S4：focus 是「右栏占满整行」，所以它必须让右栏成为当前栏（单栏形态下尤其）。
        if (!layout.value.dockFocus) revealRightColumn();
        layout.value.dockFocus = !layout.value.dockFocus;
    }

    /** Esc/restore path: leaves focus only (never collapses the dock). */
    function exitDockFocus(): void {
        layout.value.dockFocus = false;
    }

    function setDockWidth(width: number): void {
        layout.value.dockWidth = clampDockWidth(width, dockWidthMax.value);
        workspaceLayoutState.preview({
            expectedRevision: workspaceLayoutState.revision.value,
            dockWidth: layout.value.dockWidth,
        });
    }

    function flushLayout(): void {
        void workspaceLayoutState.saveNow();
    }

    return {
        layout,
        blankTabs,
        workspaceLayoutReady,
        activeBlankId,
        createBlankTab,
        clearBlankTab,
        dockOpen,
        activeDockTab,
        codeOpen,
        changesOpen,
        monitorOpen,
        membersOpen,
        delegationOpen,
        containerMode,
        effectiveActiveColumn,
        mainVisible,
        rightVisible,
        setActiveColumn,
        workbenchRootRef,
        effectiveTreeCollapsed,
        treeWidth,
        setTreeWidth,
        toggleTree,
        dockFocus,
        dockWidthMax,
        effectiveDockWidth,
        collapseDock,
        toggleDockFocus,
        exitDockFocus,
        setDockWidth,
        dockviewEnabled,
        revealRightColumn,
        flushLayout,
    };
}
