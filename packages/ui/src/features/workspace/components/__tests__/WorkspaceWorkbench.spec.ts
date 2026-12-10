import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { computed, ref } from "vue";
import { flushPromises, mount } from "@vue/test-utils";
import type { VueWrapper } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import type { Router } from "vue-router";
import WorkspaceWorkbench from "../WorkspaceWorkbench.vue";
import WorkspaceContainerTabs from "../WorkspaceContainerTabs.vue";
import { shouldRedirectAgentDeepLink } from "../workspaceDockTabs";
import {
    RAIL_WIDTH,
    TREE_COLLAPSED_WIDTH,
    WORKSPACE_LAYOUT_KEY,
    clampNavWidthForViewport,
    useWorkspaceLayout,
} from "../../../../composables/useWorkspaceLayout";
import { useAuthStore } from "../../../../stores/auth";
import { useWorkspaceStore } from "../../stores/workspace";
import { useGlobalRailState } from "../../../../components/sidebar/globalRailState";
import { DOCK_WIDTH_DEFAULT } from "../../../../lib/workbenchGeometry";
import { patchTabSessionView } from "../../../../composables/useTabWorkspaceView";
import {
    __getWorkbenchTabModelForTests,
    __resetWorkbenchTabModelForTests,
} from "../workbench/useWorkbenchTabModel";
import { registerWorkspaceTabBar, workspaceTabBarState } from "../workspaceTabBarContext";
import {
    __getWorkspaceRuntimeLayoutForTests,
    __resetWorkspaceRuntimeLayoutForTests,
    __setWorkspaceRuntimeLayoutForTests,
} from "../workbench/useWorkbenchLayoutState";

const layoutBackend = vi.hoisted(() => ({
    ready: true,
    treeWidth: null as number | null,
    dockWidth: null as number | null,
    mainFloorHintShown: false,
    generation: 0,
}));

vi.mock("../../../../composables/useUserLayout", async () => {
    const { ref: vueRef } = await import("vue");
    let generation = -1;
    let sharedValues = vueRef({
        navWidth: null,
        treeWidth: null as number | null,
        dockWidth: null as number | null,
        orgTreeWidth: null,
        sessionOrder: [] as string[],
        pinnedPanelViews: [] as string[],
        mainFloorHintShown: false,
    });
    return {
        useUserLayoutState: (options: { scope: () => { kind: string; workspaceId?: string } }) => {
            if (generation !== layoutBackend.generation) {
                generation = layoutBackend.generation;
                sharedValues = vueRef({
                    navWidth: null,
                    treeWidth: null as number | null,
                    dockWidth: null as number | null,
                    orgTreeWidth: null,
                    sessionOrder: [] as string[],
                    pinnedPanelViews: [] as string[],
                    mainFloorHintShown: false,
                });
            }
            const workspace = options.scope().kind === "workspace";
            const values = sharedValues;
            return {
                values,
                revision: vueRef(0),
                loading: vueRef(false),
                ready: vueRef(layoutBackend.ready),
                preview: (patch: {
                    treeWidth?: number | null;
                    dockWidth?: number | null;
                    mainFloorHintShown?: boolean;
                }) => {
                    if (workspace) {
                        if (typeof patch.treeWidth === "number") {
                            layoutBackend.treeWidth = patch.treeWidth;
                            values.value.treeWidth = patch.treeWidth;
                        }
                        if (typeof patch.dockWidth === "number") {
                            layoutBackend.dockWidth = patch.dockWidth;
                            values.value.dockWidth = patch.dockWidth;
                        }
                        return;
                    }
                    if (typeof patch.mainFloorHintShown === "boolean") {
                        layoutBackend.mainFloorHintShown = patch.mainFloorHintShown;
                        values.value.mainFloorHintShown = patch.mainFloorHintShown;
                    }
                },
                commit: async () => undefined,
                saveNow: async () => undefined,
                flush: async () => undefined,
                reload: async () => undefined,
                reset: () => undefined,
                destroy: () => undefined,
                scope: options.scope,
            };
        },
    };
});

const { toastWarning, toastInfo } = vi.hoisted(() => ({
    toastWarning: vi.fn<(message: string) => void>(),
    toastInfo: vi.fn<(message: string) => void>(),
}));

vi.mock("vue-sonner", () => ({
    toast: {
        warning: toastWarning,
        info: toastInfo,
        success: vi.fn<(message?: string) => void>(),
        error: vi.fn<(message?: string) => void>(),
    },
}));

/**
 * task-44：`useRoute()` 的 query 必须可改 —— 深链 `?agent=<pid>` 是**行为**，写死 `{}`
 * 就永远只能测到"没有深链"那一支。hook 里用 `vi.hoisted` 保证 mock 工厂拿到同一个对象。
 */
const routeQuery = vi.hoisted(() => ({ value: {} as Record<string, string> }));
const routerReplace = vi.hoisted(() => vi.fn<(target?: unknown) => Promise<void>>());
const routerPush = vi.hoisted(() => vi.fn<(target?: unknown) => Promise<void>>());

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn<() => void>(),
        replace: vi.fn<() => void>(),
        beforeEach: vi.fn<() => void>(),
        afterEach: vi.fn<() => void>(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    useRoute: () => ({ params: {}, path: "/workbench/workspace-1", query: routeQuery.value }),
    useRouter: () => ({
        push: routerPush as unknown as Router["push"],
        replace: routerReplace as unknown as Router["replace"],
    }),
}));

const i18n = createI18n({
    legacy: false,
    locale: "en",
    messages: {
        en: {
            workspace: {
                panelCode: "Code",
                panelChanges: "Changes",
                panelMonitor: "Monitor",
                panelAgents: "Agents",
                panelDelegation: "Delegation",
                // task-129（D-1907 rev10）/ task-6：会话配置容器页签的标签键；旧静态 context 页签的
                // panelContext 已随页签退役删除（task-6 / DSD-1453）。
                panelSessionConfig: "Session config",
                tabChatFallback: "Chat",
                toggleDelegation: "Toggle delegation",
                closePanel: "Close the auxiliary panel",
                dockTabs: "Workbench panels",
                dockOverflow: "More panels",
                dockCloseTab: "Close this panel",
                dockResize: "Resize the panel",
                dockFocusExpand: "Expand panel",
                dockFocusRestore: "Restore layout",
                dockFocusHint: "Fill the workspace with this panel",
                // task-88：主列行尾开合图标；右栏「+」菜单/空态文案（本文件挂的是真 WorkspaceDock）。
                dockToggleOpen: "Expand the right panel",
                dockToggleClose: "Collapse the right panel",
                containerPlusNew: "New tab: choose a panel type",
                dockTabOpen: "Open",
                dockEmptyHint: "No panels are open yet. Use + above to pick one.",
                expandFiles: "Expand the file tree",
                collapseFiles: "Collapse the file tree",
                mainFloorHint: "Main column below 640px",
                toggleCode: "Toggle code",
                toggleDiff: "Toggle changes",
                toggleMonitor: "Toggle monitor",
                noSession: "No active session",
                agentManagement: "Agent management",
                addWorkspace: "Add workspace",
                settingsTitle: "Workspace settings",
                scheduledTasks: { nav: "Scheduled tasks" },
            },
            sidebar: { newChat: "New chat", toolbarMore: "More" },
            auditPanels: { sessionTitle: "Audit" },
        },
    },
});

const stubs = {
    FileTreePanel: {
        emits: ["collapse"],
        template: `<div data-testid="file-tree-stub"><button data-testid="workspace-toolbar-toggle-tree" @click="$emit('collapse')" /></div>`,
    },
    FileEditor: { template: '<div data-testid="file-editor-stub" />' },
    WorkspaceChangesPanel: { template: '<div data-testid="changes-panel-stub" />' },
    SessionMonitorPanel: { template: '<div data-testid="session-monitor-stub" />' },
    SessionContextPanel: {
        props: { sessionId: { type: String, default: null } },
        template: '<div data-testid="session-context-panel-stub" />',
    },
    SessionAuditPanel: {
        props: { sessionId: { type: String, default: null } },
        template: '<div data-testid="session-audit-panel-stub" :data-session="sessionId" />',
    },
    WorkspaceAgentsPanel: {
        props: {
            workspaceId: { type: String, default: "" },
            expandPrincipalId: { type: String, default: null },
        },
        template:
            '<div data-testid="agents-panel-stub" :data-expand-principal="expandPrincipalId" />',
    },
    DelegationDagPanel: {
        props: { sessionId: { type: String, default: "" } },
        template: '<div data-testid="delegation-dag-stub" />',
    },
};

/**
 * BL-376：**本文件所有挂载都必须经此函数登记**，`afterEach` 统一 `unmount()`。
 * 原因：布局持久化是 250 ms 合并写入（`createWorkspaceLayoutWriter`）。未被卸载的实例会让
 * pending timer 活到**下一条用例**里落地，把桌面布局写进"移动端不该持久化"的断言（时红时绿）。
 */
const mountedWrappers: VueWrapper[] = [];

/**
 * The workbench now consumes the shell's layout owner. Unit mounts have no AppLayout,
 * so each mount gets the same minimal owner shape with a memory-backed global pref.
 */
function createGlobalLayoutState() {
    const values = ref({
        navWidth: null as number | null,
        treeWidth: null as number | null,
        dockWidth: null as number | null,
        orgTreeWidth: null as number | null,
        sessionOrder: [] as string[],
        pinnedPanelViews: [] as string[],
        mainFloorHintShown: layoutBackend.mainFloorHintShown,
    });
    return {
        values,
        revision: ref(0),
        loading: ref(false),
        ready: ref(true),
        preview: (patch: { mainFloorHintShown?: boolean }) => {
            if (typeof patch.mainFloorHintShown !== "boolean") return;
            layoutBackend.mainFloorHintShown = patch.mainFloorHintShown;
            values.value.mainFloorHintShown = patch.mainFloorHintShown;
        },
        commit: async () => undefined,
        saveNow: async () => undefined,
        flush: async () => undefined,
        reload: async () => undefined,
        reset: () => undefined,
        destroy: () => undefined,
        scope: () => ({ kind: "global" as const }),
    };
}

function mountWorkbench(
    props: Partial<{
        workspaceId: string;
        sessionId: string | null;
        isMobile: boolean;
    }> = {},
    // task-118：宿主探测走 `document.getElementById`（Teleport 目标必须真在 document 里），
    // 不 attachTo 的话 jsdom 里探测恒 false ⇒ 六簇走原地分支，用例会红在"投没投进去"之外的地方。
    // `realTeleport`：`src/tests/setup.ts:17-19` 把 Teleport 全局换成 `<div><slot /></div>`，
    // 要验"真的投进宿主"必须逐次退掉这个 stub（VTU 支持 `Teleport: false`）。
    mountOptions: { attachTo?: HTMLElement; realTeleport?: boolean } = {},
) {
    const isMobile = ref(props.isMobile ?? false);
    const globalLayout = createGlobalLayoutState();
    const layoutOwner = useWorkspaceLayout({
        isMobile,
        globalLayout: globalLayout as never,
    });
    const wrapper = mount(WorkspaceWorkbench, {
        props: {
            workspaceId: "workspace-1",
            sessionId: "session-1",
            isMobile: false,
            ...props,
        },
        global: {
            plugins: [i18n],
            stubs: mountOptions.realTeleport ? { ...stubs, Teleport: false } : stubs,
            provide: {
                [WORKSPACE_LAYOUT_KEY as unknown as string]: layoutOwner,
            },
        },
        ...(mountOptions.attachTo ? { attachTo: mountOptions.attachTo } : {}),
    }) as VueWrapper;
    mountedWrappers.push(wrapper);
    return wrapper;
}

afterEach(() => {
    // 卸载会把 pending 的合并写入 flush 在本用例内（`onBeforeUnmount`），下一条用例的
    // `localStorage.clear()` 就能清掉它 —— 这才是"没有活实例的 timer 跨用例"的真解。
    for (const wrapper of mountedWrappers.splice(0)) wrapper.unmount();
    // 视口也要复位：漏掉这一步会让"设了 1920"的用例把宽度漏给下一条（顺序依赖）。
    setViewport(VIEWPORT_DEFAULT);
});

function storedLayout(workspaceId = "workspace-1"): Record<string, unknown> {
    void workspaceId;
    const runtime = __getWorkspaceRuntimeLayoutForTests(workspaceId);
    if (!runtime) return {};
    return {
        dockCollapsed: runtime.dockCollapsed,
        dockTabs: runtime.dockTabs,
        activeDockTab: runtime.activeDockTab,
        treeWidth: layoutBackend.treeWidth,
        dockWidth: layoutBackend.dockWidth,
        dockFocus: runtime.dockFocus,
        activeColumn: runtime.activeColumn,
        treeCollapsed: runtime.treeCollapsed,
    };
}

function storedRightScope(
    workspaceId = "workspace-1",
    sessionId = "session-1",
): { tabs: string[]; activeId: string | null } {
    return (
        __getWorkbenchTabModelForTests(workspaceId, sessionId)?.right ?? {
            tabs: [],
            activeId: null,
        }
    );
}

function storedMainScope(
    workspaceId = "workspace-1",
    sessionId = "session-1",
): { tabs: string[]; activeId: string | null } {
    return (
        __getWorkbenchTabModelForTests(workspaceId, sessionId)?.main ?? {
            tabs: [],
            activeId: null,
        }
    );
}

function containerRow(wrapper: VueWrapper, container: "main" | "right") {
    const row = wrapper
        .findAllComponents(WorkspaceContainerTabs)
        .find((candidate) => candidate.props("containerId") === container);
    if (!row) throw new Error(`missing ${container} container row`);
    return row;
}

function mainTabIds(wrapper: VueWrapper): Array<string | undefined> {
    return wrapper
        .get('[data-testid="workspace-container-tabs"][data-container="main"]')
        .findAll("[data-tab-id]")
        .map((node) => node.attributes("data-tab-id"));
}

/**
 * D-1777/D-1778（task-65 A 段）：宽屏首启布局 = 右栏开着，files（目录树）面板在右栏容器里。
 * jsdom 报 1024 ⇒ 默认（无存储）布局是 dock 收起、无 files 页签；要测树就先显式种一份。
 */
function seedWideLayout(overrides: Record<string, unknown> = {}): void {
    layoutBackend.treeWidth = null;
    layoutBackend.dockWidth = null;
    __setWorkspaceRuntimeLayoutForTests("workspace-1", {
        treeCollapsed: false,
        treeWidth: 240,
        dockCollapsed: false,
        dockWidth: 360,
        dockTabs: ["files", "monitor"],
        activeDockTab: "files",
        activeDockTabs: { main: null, right: "files" },
        dockFocus: false,
        activeColumn: "main",
        ...overrides,
    });
    if (overrides.treeWidth !== undefined) layoutBackend.treeWidth = overrides.treeWidth as number;
    if (overrides.dockWidth !== undefined) layoutBackend.dockWidth = overrides.dockWidth as number;
}

/**
 * task-137（D-1907 图标簇收敛）：打开右栏面板的**唯一入口** —— 主列行尾开合图标
 * `workspace-dock-toggle` → 右栏页签行「+」`workspace-container-plus-right` → 类型项
 * `dock-reopen-item-<id>`。旧的六颗工具栏图标（`workspace-toolbar-*`）已整体退役。
 * 幂等：已开就只选中 —— 与产品语义一致（重复触发 = 聚焦，不收起整列）。
 */
async function openPanel(wrapper: VueWrapper, id: string): Promise<void> {
    const toggle = wrapper.get('[data-testid="workspace-dock-toggle"]');
    if (toggle.attributes("aria-pressed") !== "true") await toggle.trigger("click");
    const tab = wrapper.find(`[data-testid="dock-tab-${id}"]`);
    if (tab.exists()) {
        await tab.trigger("click");
    } else {
        await wrapper.get('[data-testid="workspace-container-plus-right"]').trigger("click");
        // task-1526 / task-1642：右栏「+」先建空白页签，面板选择在页签体内完成。
        // 默认磁贴只露 4 项；其余面板走同一选择器的搜索路径。
        const tile = wrapper.find(`[data-testid="dock-panel-picker-tile-${id}"]`);
        if (tile.exists()) {
            await tile.trigger("click");
        } else {
            await wrapper.get('[data-testid="dock-panel-picker-search"]').setValue(id);
            await wrapper.get(`[data-testid="dock-panel-picker-option-${id}"]`).trigger("click");
        }
    }
    await flushPromises();
}

/** S3b P2-9: writes are coalesced, so persistence assertions have to poll. */
async function expectStored(check: () => void): Promise<void> {
    await vi.waitFor(check, { timeout: 2000, interval: 20 });
}

/**
 * D-1829 后：**视口只影响破不破 640 的提示，不再改变形态**。桌面恒两栏（右栏恒渲染），
 * 所以本文件绝大多数用例与视口无关；唯一要记住的是 `innerWidth` 仍是挤压模型的兜底行宽
 * （本文件挂载时没有布局 provider），破线提示会在 `innerWidth − 360 < 640` 的用例里触发 ——
 * 断言提示次数的用例要显式 `setViewport` 取数，别拿产品阈值来对。
 */
const VIEWPORT_DEFAULT = window.innerWidth;
function setViewport(width: number): void {
    window.innerWidth = width;
    window.dispatchEvent(new Event("resize"));
}

/** 桌面两栏 + **空右栏**（显式种子：<1800 首启现在也带 files 页签，别让默认值决定用例）。 */
function seedDesktopDock(overrides: Record<string, unknown> = {}): void {
    setViewport(1920);
    seedWideLayout({ dockTabs: [], activeDockTab: null, dockCollapsed: true, ...overrides });
}

beforeEach(() => {
    routeQuery.value = {};
    setActivePinia(createPinia());
    localStorage.clear();
    __resetWorkbenchTabModelForTests();
    __resetWorkspaceRuntimeLayoutForTests();
    layoutBackend.treeWidth = null;
    layoutBackend.dockWidth = null;
    layoutBackend.mainFloorHintShown = false;
    layoutBackend.generation += 1;
    useGlobalRailState().value.open = true;
    // BL-359：清掉 toast 的**调用记录**。`not.toHaveBeenCalled()` 断的是"本用例没触发"，
    // 但前一条用例的调用残留在同一个 mock 上 ⇒ 用例顺序一变就红。
    toastWarning.mockClear();
    toastInfo.mockClear();
    const auth = useAuthStore();
    auth.$patch({
        token: "token",
        user: { id: "user-1", email: "test@xihe.local" },
        workspace: { id: "workspace-1", name: "Mock Workspace", ownerId: "user-1" },
    });
});

/**
 * task-174（S2b）：页签行的计数**只针对 dock** —— 容器页签行（树/内容）是独立的一层，
 * 用全页 `[role="tab"]` 数会把两层混在一起（本轮实测：四条用例各 +1，全部来自树容器行）。
 */
const DOCK_TAB = '[aria-label="Workbench panels"] [role="tab"]';

describe("WorkspaceWorkbench skeleton (PLAN-0582 S2)", () => {
    it("opens the private-notes panel once on a new mobile session when the preference is enabled", async () => {
        localStorage.setItem("xihe-scratchpad-open-in-new-session", "1");
        localStorage.setItem("xihe-scratchpad-open-next-session", "1");

        const wrapper = mountWorkbench({ isMobile: true });
        await flushPromises();

        expect(wrapper.emitted("mobile-toggle-notes")).toHaveLength(1);
        expect(localStorage.getItem("xihe-scratchpad-open-next-session")).toBeNull();
    });

    it("applies the pending notes preference when the session changes without remounting", async () => {
        const wrapper = mountWorkbench({ isMobile: true });
        await flushPromises();

        expect(wrapper.emitted("mobile-toggle-notes")).toBeUndefined();
        localStorage.setItem("xihe-scratchpad-open-in-new-session", "1");
        localStorage.setItem("xihe-scratchpad-open-next-session", "1");

        await wrapper.setProps({ sessionId: "session-2" });
        await flushPromises();

        expect(wrapper.emitted("mobile-toggle-notes")).toHaveLength(1);
        expect(localStorage.getItem("xihe-scratchpad-open-next-session")).toBeNull();
    });

    it("renders the toolbar, the file tree (right container files panel) and the conversation slot", async () => {
        seedWideLayout();
        const wrapper = mountWorkbench();
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-workbench"]').exists()).toBe(true);
        // D-1777/D-1778：树是右栏容器的 files 面板（不再是中栏里的独立列）。
        expect(wrapper.find('[data-testid="workspace-file-tree"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="file-tree-stub"]').exists()).toBe(true);
        // task-137：面板入口 = 主列行尾的开合图标（六颗工具栏图标已退役）。
        expect(wrapper.find('[data-testid="workspace-dock-toggle"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="dock-tab-files"]').exists()).toBe(true);
        expect(
            wrapper
                .get('[data-testid="workspace-container-tabs"][data-container="right"]')
                .exists(),
        ).toBe(true);
    });

    it("uses the measured workbench width for the dock cap (task-486 ④)", async () => {
        seedWideLayout();
        setViewport(1920);
        const originalRect = HTMLElement.prototype.getBoundingClientRect;
        const rectSpy = vi
            .spyOn(HTMLElement.prototype, "getBoundingClientRect")
            .mockImplementation(function workspaceWorkbenchRect(this: HTMLElement) {
                if (this.dataset.testid === "workspace-workbench") {
                    return {
                        width: 1600,
                        height: 800,
                        top: 0,
                        left: 0,
                        right: 1600,
                        bottom: 800,
                        x: 0,
                        y: 0,
                        toJSON: () => ({}),
                    } as DOMRect;
                }
                return originalRect.call(this);
            });
        vi.stubGlobal(
            "ResizeObserver",
            class {
                constructor(_callback: ResizeObserverCallback) {}
                observe(): void {}
                unobserve(): void {}
                disconnect(): void {}
            },
        );

        try {
            const wrapper = mountWorkbench();
            await flushPromises();

            // 1600 − MAIN_USABLE_MIN_WIDTH(320); if the template ref is not wired,
            // the fallback row width (viewport-based) produces a different cap.
            expect(wrapper.get('[data-testid="dock-resizer"]').attributes("aria-valuemax")).toBe(
                "1280",
            );
        } finally {
            rectSpy.mockRestore();
            vi.unstubAllGlobals();
        }
    });

    it("task-137：唯一面板入口（行尾开合图标）钉在主列容器页签行、不在右栏子树内", async () => {
        // 为什么必须有这条：入口若是落在右栏子树里，折叠时整列不渲染 ⇒ 控件跟着消失，
        // 用户再也没有展开通道（D-1907 rev7 §4.1）。所以它必须挂在**主列**页签行行尾。
        seedWideLayout();
        // 两处都要显式指定：`src/tests/setup.ts:17-19` 把 Teleport 全局换成 `<div><slot /></div>`
        // （要验"真的投进宿主"必须退掉它），而宿主探测读 `document`（不 attachTo 恒 false）。
        const wrapper = mountWorkbench({}, { attachTo: document.body, realTeleport: true });
        await flushPromises();
        await wrapper.vm.$nextTick();

        const host = wrapper.get(
            '[data-testid="workspace-container-tabs"][data-container="main"] #workspace-nav-actions',
        );
        expect(host.exists()).toBe(true);
        // 右栏折叠后开关必须仍在 ⇒ 宿主不得落在右栏子树（D-1907 rev5 / §4.1）。
        expect(wrapper.find('[data-container="right"] #workspace-nav-actions').exists()).toBe(
            false,
        );
        // task-137：六簇退役后宿主留空（等 task-118 定稿再决定去留），入口是同一行行尾的
        // 开合图标 —— 它必须落在主列页签行内，且**不得**出现在右栏子树里。
        const entry = wrapper.get(
            '[data-testid="workspace-container-tabs"][data-container="main"] [data-testid="workspace-dock-toggle"]',
        );
        expect(entry.attributes("aria-pressed")).toBeDefined();
        expect(
            wrapper.find('[data-container="right"] [data-testid="workspace-dock-toggle"]').exists(),
        ).toBe(false);
    });

    it("D4（task-94 S5）：<1800 首启就带 files 页签，不是「树不在这个版本里」", async () => {
        // 旧缺口（C2）：1024 档首启 `dockTabs=[]` ⇒ 右栏没有树，用户会以为树不存在。
        setViewport(1024);
        const wrapper = mountWorkbench();
        await flushPromises();

        // 两档差异只剩「dock 是否已展开」：<1800 仍收起。
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(false);

        // 但 files 已经在页签集合里（首启默认值给的，不是用户自己找出来的）。
        await openPanel(wrapper, "code");
        await expectStored(() =>
            expect(storedRightScope().tabs).toEqual(["files", "monitor", "code"]),
        );
        expect(storedRightScope().activeId).toBe("code");

        // 切到 files ⇒ 恰好 1 个文件树面板（D4 判据后半句）。
        await wrapper.get('[data-testid="dock-tab-files"]').trigger("click");
        expect(wrapper.findAll('[data-testid="workspace-file-tree"]')).toHaveLength(1);
    });

    it("opens the dock on the requested tab and mounts only that panel", async () => {
        seedDesktopDock();
        const wrapper = mountWorkbench();
        await flushPromises();

        await openPanel(wrapper, "code");

        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);
        // task-137：旧的「哪颗图标亮着」读数已随图标退役；等价判据 = 右栏处于展开态
        // （行尾开合图标 aria-pressed）且目标页签是选中的那个。
        expect(
            wrapper.get('[data-testid="workspace-dock-toggle"]').attributes("aria-pressed"),
        ).toBe("true");
        expect(wrapper.find('[data-testid="dock-tab-code"]').attributes("aria-selected")).toBe(
            "true",
        );
        expect(wrapper.find('[data-testid="workspace-workbench-mobile"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="file-editor-stub"]').exists()).toBe(true);

        await openPanel(wrapper, "changes");

        // Two tabs stay open; the inactive one keeps its tab but not its content.
        expect(wrapper.findAll(DOCK_TAB)).toHaveLength(2);
        expect(wrapper.find('[data-testid="dock-tab-code"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="file-editor-stub"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="changes-panel-stub"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="dock-tab-code"]').attributes("aria-selected")).toBe(
            "false",
        );
    });

    it("opens the delegation DAG panel from the dock type picker (PLAN-0659 T1.4)", async () => {
        const wrapper = mountWorkbench();
        await flushPromises();

        const entry = wrapper.get('[data-testid="workspace-dock-toggle"]');
        expect(entry.attributes("aria-pressed")).toBe("false");
        await openPanel(wrapper, "delegation");

        // dock 里多出 delegation tab，且渲染的是委派面板（不是别的面板的槽位）。
        expect(wrapper.get('[data-testid="dock-tab-delegation"]').text()).toContain("Delegation");
        expect(wrapper.find('[data-testid="delegation-dag-stub"]').exists()).toBe(true);
        expect(entry.attributes("aria-pressed")).toBe("true");
        await expectStored(() => {
            expect(storedRightScope().tabs).toContain("delegation");
            expect(storedRightScope().activeId).toBe("delegation");
        });
    });

    it("opens the session audit panel from the main-row audit entry (task-2257)", async () => {
        const wrapper = mountWorkbench();
        await flushPromises();

        await wrapper.get('[data-testid="workspace-audit-entry"]').trigger("click");
        await flushPromises();

        expect(wrapper.get('[data-testid="dock-tab-audit"]').text()).toContain("Audit");
        await expectStored(() => {
            expect(storedRightScope().tabs).toContain("audit");
            expect(storedRightScope().activeId).toBe("audit");
        });
        wrapper.unmount();
    });

    /**
     * task-88 ③：旧语义「再点已激活的面板图标 = 收起整列」被用户判为缺陷（点自己正在看的面板，
     * 面板却消失了）。现在面板簇只负责「打开/聚焦」，**收起只有两条显式通道**：行尾开合图标
     * `workspace-dock-toggle` 与面板关闭按钮 `workspace-aux-close`。
     */
    it("重复点已激活的面板图标只聚焦、不收起整列，收起走行尾开合图标（task-88 ③④）", async () => {
        seedDesktopDock();
        const wrapper = mountWorkbench();
        await flushPromises();

        await openPanel(wrapper, "code");
        await openPanel(wrapper, "code");

        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);
        await expectStored(() => {
            expect(storedLayout().dockCollapsed).toBe(false);
            expect(storedRightScope().tabs).toEqual(["code"]);
            expect(storedRightScope().activeId).toBe("code");
        });

        // ④：开合图标在主列行尾，展开态 aria-pressed=true；点一次 = 收起（页签保留）。
        const toggle = wrapper.get('[data-testid="workspace-dock-toggle"]');
        expect(toggle.attributes("aria-pressed")).toBe("true");
        await toggle.trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(false);
        await expectStored(() => {
            expect(storedLayout().dockCollapsed).toBe(true);
            expect(storedRightScope().tabs).toEqual(["code"]);
        });

        // 折叠态控件仍在（这就是它落主列而不是右栏内部的原因），再点回来不重复页签。
        const reopen = wrapper.get('[data-testid="workspace-dock-toggle"]');
        expect(reopen.attributes("aria-pressed")).toBe("false");
        await reopen.trigger("click");
        await flushPromises();
        expect(wrapper.findAll(DOCK_TAB)).toHaveLength(1);
        await expectStored(() => expect(storedLayout().dockCollapsed).toBe(false));
    });

    /** task-88 ②：0 页签是可达态 —— 展开右栏必须给空态 + 「+」，而不是「点了没反应」。 */
    it("0 页签时展开右栏：空态 + 「+」都在，开合图标 aria-pressed 跟随（task-88 ②④）", async () => {
        seedDesktopDock();
        const wrapper = mountWorkbench();
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(false);
        await wrapper.get('[data-testid="workspace-dock-toggle"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="dock-empty-state"]').text()).toContain(
            "No panels are open yet",
        );
        expect(wrapper.get('[data-testid="workspace-container-plus-right"]').exists()).toBe(true);
        expect(
            wrapper.get('[data-testid="workspace-dock-toggle"]').attributes("aria-pressed"),
        ).toBe("true");
    });

    it("closes dock tabs and rolls the dock up when the last one closes", async () => {
        seedDesktopDock();
        const wrapper = mountWorkbench();
        await flushPromises();

        await openPanel(wrapper, "code");
        await openPanel(wrapper, "monitor");
        expect(wrapper.findAll(DOCK_TAB)).toHaveLength(2);

        await wrapper.get('[data-testid="dock-tab-close-monitor"]').trigger("click");
        expect(wrapper.findAll(DOCK_TAB)).toHaveLength(1);
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);

        // Middle click closes the remaining tab and the empty dock rolls up.
        await wrapper.get('[data-testid="dock-tab-code"]').trigger("auxclick", { button: 1 });
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(false);
        await expectStored(() => {
            expect(storedLayout().dockTabs).toEqual([]);
            expect(storedLayout().dockCollapsed).toBe(true);
        });
    });

    it("activates the neighbouring tab when the active tab closes (right first, then left)", async () => {
        // PLAN-0626 D26-13: browser-tab convention instead of "always jump to the first tab".
        seedDesktopDock();
        const wrapper = mountWorkbench();
        await flushPromises();

        // Strip order: code, changes, monitor.
        await openPanel(wrapper, "code");
        await openPanel(wrapper, "changes");
        await openPanel(wrapper, "monitor");
        expect(wrapper.findAll(DOCK_TAB)).toHaveLength(3);

        // Close the middle tab while it is active: its right neighbour takes over.
        await wrapper.get('[data-testid="dock-tab-changes"]').trigger("click");
        expect(wrapper.get('[data-testid="dock-tab-changes"]').attributes("aria-selected")).toBe(
            "true",
        );
        await wrapper.get('[data-testid="dock-tab-close-changes"]').trigger("click");
        expect(wrapper.get('[data-testid="dock-tab-monitor"]').attributes("aria-selected")).toBe(
            "true",
        );
        expect(wrapper.get('[data-testid="dock-tab-code"]').attributes("aria-selected")).toBe(
            "false",
        );

        // The rightmost active tab has no right neighbour, so the left one wins.
        await wrapper.get('[data-testid="dock-tab-close-monitor"]').trigger("click");
        expect(wrapper.get('[data-testid="dock-tab-code"]').attributes("aria-selected")).toBe(
            "true",
        );
        expect(wrapper.findAll(DOCK_TAB)).toHaveLength(1);
    });

    it("expands the dock across the main column without unmounting it (D26-04)", async () => {
        const wrapper = mountWorkbench(),
            // Queried before focusing: the element survives a v-show toggle, so holding
            // the reference also proves the column was not remounted.
            center = wrapper.get("[data-main-hidden]");
        await flushPromises();
        await openPanel(wrapper, "code");

        await wrapper.get('[data-testid="dock-focus-toggle"]').trigger("click");

        // The main column is only hidden: unmounting it would drop the chat SSE.
        expect(center.attributes("data-main-hidden")).toBe("true");
        expect((center.element as HTMLElement).style.display).toBe("none");
        // The dock is the growing flex child and its resizer is gone.
        expect(wrapper.get('[data-testid="workspace-aux-panel"]').classes()).toContain("flex-1");
        expect(wrapper.find('[data-testid="dock-resizer"]').exists()).toBe(false);
        // task-81：整个中栏也退场，不只是藏里面那一列。
        // 只藏 workspace-main 时，它的祖父 workspace-center 仍是 flex-grow:1 的空盒子
        // ⇒ 跟右栏各拿 50%（实测 dock/workbench = 0.5003，「放大面板」只占半页）。
        // jsdom 没有布局引擎、量不到宽度（先例见 layouts/__tests__/AppLayout.spec.ts:191-197），
        // 所以这里只断机制；份额由 e2e/mock/task81-focus-share.spec.ts 断。
        const centerWrapper = wrapper.get('[data-testid="workspace-center"]');
        expect(centerWrapper.exists()).toBe(true); // 仍是 v-show：挂载着，只是不参与布局
        expect((centerWrapper.element as HTMLElement).style.display).toBe("none");
        // Focus is persisted and never reports a forced-floating fallback.
        await expectStored(() => expect(storedLayout().dockFocus).toBe(true));
        expect(toastWarning).not.toHaveBeenCalled();
    });

    it("restores the previous width when focus ends (D26-04)", async () => {
        seedDesktopDock();
        const wrapper = mountWorkbench();
        await flushPromises();
        await openPanel(wrapper, "code");
        await wrapper.get('[data-testid="dock-resizer"]').trigger("keydown", { key: "ArrowLeft" });
        await expectStored(() =>
            expect(storedLayout().dockWidth).toBeGreaterThan(DOCK_WIDTH_DEFAULT),
        );
        const resizedWidth = storedLayout().dockWidth as number;

        await wrapper.get('[data-testid="dock-focus-toggle"]').trigger("click");
        expect(
            wrapper.get('[data-testid="workspace-aux-panel"]').attributes("style"),
        ).toBeUndefined();

        await wrapper.get('[data-testid="dock-focus-toggle"]').trigger("click");

        // Back to the stored (non-focus) geometry: width 480, resizer available again.
        expect(wrapper.get('[data-testid="workspace-aux-panel"]').attributes("style")).toContain(
            `width: ${resizedWidth}px`,
        );
        expect(wrapper.find('[data-testid="dock-resizer"]').exists()).toBe(true);
        expect(wrapper.get("[data-main-hidden]").isVisible()).toBe(true);
        // task-81：中栏整列也必须还原回场上（v-show 撤回 ⇒ 不再 display:none）。
        expect(
            (wrapper.get('[data-testid="workspace-center"]').element as HTMLElement).style.display,
        ).not.toBe("none");
        await expectStored(() => expect(storedLayout().dockFocus).toBe(false));
    });

    it("leaves focus on Escape without rolling the dock up (D26-04)", async () => {
        const wrapper = mountWorkbench();
        await flushPromises();
        await openPanel(wrapper, "code");
        await wrapper.get('[data-testid="dock-focus-toggle"]').trigger("click");

        window.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape", bubbles: true }));
        await flushPromises();

        // Focused docks are flex children, so the floating-only Escape rule must not
        // apply; Escape restores the layout instead of closing the panel.
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);
        expect(
            wrapper.get('[data-testid="workspace-aux-panel"]').attributes("data-dock-focus"),
        ).toBe("false");
        expect(wrapper.get("[data-main-hidden]").isVisible()).toBe(true);
    });

    it("clears focus when the dock collapses (D26-05)", async () => {
        const wrapper = mountWorkbench();
        await flushPromises();
        await openPanel(wrapper, "code");
        await wrapper.get('[data-testid="dock-focus-toggle"]').trigger("click");

        await wrapper.get('[data-testid="workspace-aux-close"]').trigger("click");

        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(false);
        // The main column comes back and the stored flag is cleared with the collapse.
        expect(wrapper.get("[data-main-hidden]").isVisible()).toBe(true);
        await expectStored(() => {
            expect(storedLayout().dockCollapsed).toBe(true);
            expect(storedLayout().dockFocus).toBe(false);
        });
    });

    it("no longer opens a context tab through openDockTab (task-6 / DSD-1453)", async () => {
        // task-6：静态 context 页签退役 ⇒ 值域外 id 一律拒绝。判据是「页签行里不出现、
        // 也没有 hidden 的 sticky 副本」——会话信息只走 pane:right:session-config:<sid>。
        const wrapper = mountWorkbench();
        await flushPromises();

        (wrapper.vm as unknown as { openDockTab: (id: string) => void }).openDockTab("context");
        await flushPromises();

        expect(wrapper.find('[data-testid="dock-tab-context"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="dock-sticky-panel-context"]').exists()).toBe(false);
        // 反证：同一个入口对合法 id 仍然生效（不是把 openDockTab 整个禁掉）。
        (wrapper.vm as unknown as { openDockTab: (id: string) => void }).openDockTab("code");
        await flushPromises();
        expect(wrapper.get('[data-testid="dock-tab-code"]').attributes("aria-selected")).toBe(
            "true",
        );
    });

    it("rejects the retired `agents` dock tab (task-1409: the members page is its only host)", async () => {
        // 迁页残留清理：`agents` 已退出 dock 值域，任何旧入口（旧载荷回放 / exposed 手调）
        // 都不许把页签塞回页签行；它不会渲染、也不会挂载面板。
        const wrapper = mountWorkbench();
        await flushPromises();

        (wrapper.vm as unknown as { openDockTab: (id: string) => void }).openDockTab("agents");
        await flushPromises();

        expect(wrapper.find('[data-testid="dock-tab-agents"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="agents-panel-stub"]').exists()).toBe(false);
    });

    it("opens the session-config container tab from the chat-summary hop and focuses instead of duplicating (task-129)", async () => {
        seedDesktopDock();
        const wrapper = mountWorkbench();
        await flushPromises();
        const workbench = wrapper.vm as unknown as {
            openSessionConfigTab: (sessionId: string | null) => void;
        };

        workbench.openSessionConfigTab("session-1");
        await flushPromises();

        // id 走 138 的三元组：容器 + 会话都在 id 里 ⇒ 两栏/两会话各一份不会撞。
        const tabId = "pane:right:session-config:session-1";
        expect(wrapper.get(`[data-testid="dock-tab-${tabId}"]`).attributes("aria-selected")).toBe(
            "true",
        );
        expect(wrapper.find('[data-testid="session-context-panel-stub"]').exists()).toBe(true);

        // 门（卡面 rev2）：再点一次只**聚焦**，不新增第二个会话配置页签。
        workbench.openSessionConfigTab("session-1");
        await flushPromises();
        expect(
            wrapper.findAll('[data-testid^="dock-tab-pane:right:session-config:"]'),
        ).toHaveLength(1);
    });

    it("lists session-config in the main container picker and opens it in the right container (task-129)", async () => {
        seedDesktopDock();
        const wrapper = mountWorkbench();
        await flushPromises();

        await wrapper.get('[data-testid="workspace-container-plus-main"]').trigger("click");
        await wrapper.get('[data-testid="dock-panel-picker-search"]').setValue("session-config");
        await wrapper
            .get('[data-testid="dock-panel-picker-option-session-config"]')
            .trigger("click");
        await flushPromises();

        expect(
            wrapper
                .get('[data-testid="dock-tab-pane:right:session-config:session-1"]')
                .attributes("aria-selected"),
        ).toBe("true");
    });

    it("task-2183：从选择器打开 audit ⇒ 生成 pane:right:audit 并渲染审计面板", async () => {
        seedDesktopDock();
        const wrapper = mountWorkbench();
        await flushPromises();

        await wrapper.get('[data-testid="workspace-container-plus-main"]').trigger("click");
        // task-2165 / WUI-010：默认磁贴集合已含 audit，首屏不搜索也应可直接点开。
        expect(wrapper.find('[data-testid="dock-panel-picker-tile-audit"]').exists()).toBe(true);
        await wrapper.get('[data-testid="dock-panel-picker-search"]').setValue("audit");
        await wrapper.get('[data-testid="dock-panel-picker-option-audit"]').trigger("click");
        await flushPromises();

        // 选择器路径必须收敛到与会话绑定的 pane id，而不是裸 `audit`。
        expect(
            wrapper.get('[data-testid="dock-tab-pane:right:audit"]').attributes("aria-selected"),
        ).toBe("true");
        const panel = wrapper.get('[data-testid="session-audit-panel-stub"]');
        expect(panel.attributes("data-session")).toBe("session-1");
        // 反证：裸 id 没有静态槽位，不该被当成第二条身份同时出现。
        expect(wrapper.find('[data-testid="dock-tab-audit"]').exists()).toBe(false);
    });

    it("persists the session-config tab per container and drops it on close (task-129)", async () => {
        seedDesktopDock();
        const wrapper = mountWorkbench();
        await flushPromises();
        const tabId = "pane:right:session-config:session-1";
        (wrapper.vm as unknown as { openDockTab: (id: string) => void }).openDockTab(tabId);
        await flushPromises();

        await expectStored(() => {
            expect(storedRightScope().tabs).toEqual([tabId]);
            // 激活态写进**右栏**槽位（138 的两槽模型），旧镜像同步为 right 的值。
            expect(storedRightScope().activeId).toBe(tabId);
        });

        await wrapper.get(`[data-testid="dock-tab-close-${tabId}"]`).trigger("click");
        await flushPromises();

        await expectStored(() => {
            expect(storedRightScope().tabs).toEqual([]);
            expect(storedRightScope().activeId).toBeNull();
        });
        // 关掉后不残留：面板体与容器列一起消失（0 页签 ⇒ 收起，既有语义）。
        expect(wrapper.find('[data-testid="session-context-panel-stub"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(false);
    });

    it("keeps width and collapsed state independent (collapse then re-open restores the width)", async () => {
        seedDesktopDock();
        const wrapper = mountWorkbench();
        await flushPromises();

        await openPanel(wrapper, "code");
        await wrapper.get('[data-testid="dock-resizer"]').trigger("keydown", { key: "ArrowLeft" });
        await expectStored(() =>
            expect(storedLayout().dockWidth).toBeGreaterThan(DOCK_WIDTH_DEFAULT),
        );
        const resizedWidth = storedLayout().dockWidth as number;
        expect(wrapper.get('[data-testid="workspace-aux-panel"]').attributes("style")).toContain(
            `width: ${resizedWidth}px`,
        );

        await wrapper.get('[data-testid="workspace-aux-close"]').trigger("click");
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(false);
        // Collapsing must not rewrite the stored width.
        await expectStored(() => expect(storedLayout().dockWidth).toBe(resizedWidth));

        await openPanel(wrapper, "code");
        expect(wrapper.get('[data-testid="workspace-aux-panel"]').attributes("style")).toContain(
            `width: ${resizedWidth}px`,
        );
    });

    it("persists the file tree collapse state per workspace", async () => {
        seedWideLayout();
        const wrapper = mountWorkbench();
        await flushPromises();

        await wrapper.get('[data-testid="workspace-toolbar-toggle-tree"]').trigger("click");
        expect(wrapper.find('[data-testid="workspace-file-tree"]').exists()).toBe(false);
        await expectStored(() => expect(storedLayout().treeCollapsed).toBe(true));

        await wrapper.get('[data-testid="workspace-tree-expand"]').trigger("click");
        expect(wrapper.find('[data-testid="workspace-file-tree"]').exists()).toBe(true);
        await expectStored(() => expect(storedLayout().treeCollapsed).toBe(false));
    });

    it("swaps to a fresh layout when the workspace changes", async () => {
        const wrapper = mountWorkbench();
        await flushPromises();
        await openPanel(wrapper, "code");
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);

        await wrapper.setProps({ workspaceId: "workspace-2" });

        // D-1777/D-1778：不同工作区回到默认布局。jsdom 1024 ⇒ <1800 右栏不占位，
        // files 页签不在默认 set 里 ⇒ 树不渲染（C2 已知缺口，task-94 承接）。
        expect(wrapper.find('[data-testid="workspace-file-tree"]').exists()).toBe(false);

        // Going back restores the first workspace's own set.
        await wrapper.setProps({ workspaceId: "workspace-1" });
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);
    });

    it("keeps the mobile body chat-first without rendering the tree or the dock", async () => {
        const wrapper = mountWorkbench({ isMobile: true });
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-workbench-mobile"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-file-editor-mobile"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="file-editor-stub"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-file-tree"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-toolbar-files-mobile"]').exists()).toBe(true);
    });

    it("never persists layout from the mobile sheet", async () => {
        const wrapper = mountWorkbench({ isMobile: true });
        await flushPromises();

        // Mobile has no tree panel and no dock: nothing may be persisted.
        await wrapper.get('[data-testid="workspace-toolbar-files-mobile"]').trigger("click");

        expect(localStorage.getItem("xihe-layout-ws:workspace-1")).toBeNull();
    });

    it("shows the editor only after an explicit file selection on mobile", async () => {
        const wrapper = mountWorkbench({ isMobile: true });
        await flushPromises();
        const ws = useWorkspaceStore();

        expect(wrapper.find('[data-testid="workspace-workbench-mobile"]').exists()).toBe(true);
        ws.openDirectory("src");
        await flushPromises();
        expect(wrapper.find('[data-testid="workspace-file-editor-mobile"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="file-editor-stub"]').exists()).toBe(true);

        ws.activeDirPath = null;
        await flushPromises();
        expect(wrapper.find('[data-testid="workspace-file-editor-mobile"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-workbench-mobile"]').exists()).toBe(true);
    });
});
describe("WorkspaceWorkbench workspace switch (PLAN-0582 S3a audit P0)", () => {
    it("clears the open file buffer on a mobile workspace switch too", async () => {
        const wrapper = mountWorkbench({ isMobile: true });
        await flushPromises();
        const ws = useWorkspaceStore();
        ws.openFiles.set("notes.md", {
            path: "notes.md",
            content: "workspace A content",
            originalContent: "workspace A content",
            modified: true,
            language: "markdown",
        });
        ws.activeFilePath = "notes.md";
        expect(ws.openFiles.size).toBe(1);

        // Mobile must run the same reset: the sheet renders the tree and the editor,
        // so a stale buffer would be saved into the *new* workspace.
        await wrapper.setProps({ workspaceId: "workspace-2" });
        await flushPromises();

        expect(ws.openFiles.size).toBe(0);
        expect(ws.activeFilePath).toBeNull();
    });
});
/**
 * D-1829（条目 58B，用户 2026-11-18 裁定）取代 task-94 S2/S4 的桌面单栏出口。
 *
 * <p>历史链：PLAN-0582 S3b §4「让尽就转浮窗」→ `D-1754 ④` 判据 3 禁浮窗 → task-94 S2 出口改
 * 桌面切单栏 → **`D-1829`：主列允许破 640 + 首次破线一次性提示**（禁浮窗是用户明确的话，
 * 640 是 Lead 自定底线；A 关 dock 否决 = pinned 静默失效）。桌面从此恒两栏；单栏只剩移动壳
 * （`isMobile`，`D-1545` 既有机制）一个入口。</p>
 */
describe("WorkspaceWorkbench 破 640 底线（D-1829，取代 task-94 S2/S4 桌面单栏）", () => {
    it("装不下两栏时主列破 640：两栏仍同行，首次破线给一次性提示并落标记", async () => {
        // 本文件挂载时没有布局 provider ⇒ 行宽按 innerWidth 兜底：900 − 360 = 540 < 640 ⇒ 破线。
        setViewport(900);
        seedWideLayout({
            dockTabs: ["files"],
            activeDockTab: "files",
            dockCollapsed: false,
        });
        const wrapper = mountWorkbench();
        await flushPromises();

        // 桌面恒两栏：切换器不出现（它只属于移动壳单栏）。
        expect(wrapper.find('[data-testid="workspace-container-switcher"]').exists()).toBe(false);
        // 右栏照常渲染（pinned 不被静默关掉），树**恰好一个**。
        expect(wrapper.findAll('[data-testid="workspace-file-tree"]')).toHaveLength(1);
        // 主列**照常可见**（负例：若退回单栏形态，这里会被 v-show 藏掉 ⇒ 红）。
        expect(wrapper.get("[data-main-hidden]").isVisible()).toBe(true);
        expect(wrapper.get("[data-main-hidden]").attributes("data-main-column-visible")).toBe(
            "true",
        );

        // 首次破线：一次性提示（info，不是警告 —— 用户裁定的可接受形态）+ 标记落盘。
        expect(toastInfo).toHaveBeenCalledTimes(1);
        expect(toastInfo).toHaveBeenCalledWith("Main column below 640px");
        expect(layoutBackend.mainFloorHintShown).toBe(true);
        // 不给警告色、不态变浮窗。
        expect(toastWarning).not.toHaveBeenCalled();
        expect(
            wrapper.get('[data-testid="workspace-aux-panel"]').attributes("data-dock-mode"),
        ).toBe("pinned");
        // 形态不落盘（D-1552/D-1222 ⑥：不新增第二个持久键）。
        expect(storedLayout()).not.toHaveProperty("singleColumn");
    });

    it("破线提示只给一次：标记在，再破线也不重复提示", async () => {
        setViewport(900);
        // 标记已存在（模拟"上一个会话提示过"）⇒ 这次破线静默。
        layoutBackend.mainFloorHintShown = true;
        seedWideLayout({
            dockTabs: ["files"],
            activeDockTab: "files",
            dockCollapsed: false,
        });
        const wrapper = mountWorkbench();
        await flushPromises();

        // 形态照旧（两栏同行），只是这次没有提示 —— 「不是每次」的判据就钉在这里。
        expect(wrapper.find('[data-testid="workspace-container-switcher"]').exists()).toBe(false);
        expect(wrapper.get("[data-main-hidden]").isVisible()).toBe(true);
        expect(toastInfo).not.toHaveBeenCalled();
        expect(layoutBackend.mainFloorHintShown).toBe(true);

        // 视口来回穿越破线（900 ↔ 1920）也不补提示。
        setViewport(1920);
        window.dispatchEvent(new Event("resize"));
        await flushPromises();
        setViewport(900);
        window.dispatchEvent(new Event("resize"));
        await flushPromises();
        expect(toastInfo).not.toHaveBeenCalled();
    });

    it("不破线时不提示（1400 档行宽 1400 − 56 − 280 − 360 = 704 ≥ 640）", async () => {
        setViewport(1400);
        seedWideLayout({
            dockTabs: ["files"],
            activeDockTab: "files",
            dockCollapsed: false,
        });
        mountWorkbench();
        await flushPromises();

        expect(toastInfo).not.toHaveBeenCalled();
        expect(layoutBackend.mainFloorHintShown).toBe(false);
    });

    it("右栏收起时不提示（没有第二栏要分流，主列整行 900 ≥ 640）", async () => {
        setViewport(900);
        seedWideLayout({ dockTabs: [], activeDockTab: null, dockCollapsed: true });
        mountWorkbench();
        await flushPromises();

        expect(toastInfo).not.toHaveBeenCalled();
    });

    it("移动壳单栏不受影响：isMobile 下既不提示也不渲染桌面右栏", async () => {
        setViewport(900);
        layoutBackend.mainFloorHintShown = true;
        const wrapper = mountWorkbench({ isMobile: true });
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-workbench-mobile"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="file-editor-stub"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(false);
        expect(toastInfo).not.toHaveBeenCalled();
    });

    /**
     * **实测修正 Lead 的推断**（`D-1789`：以实测为准）：两条绕过路径确实存在
     * （`toggleDockTab` / `closeDockTab` 不走 `collapseDock`），而在 `D-1829` 后的当前树里
     * **结构性推不出白屏** —— `containerMode` 只看 `isMobile`，桌面恒 `desktop` 两栏都渲染、
     * 中栏自然可见；而 `isMobile` 那条路（`containerMode` 恒 single）的移动壳渲染的是
     * `FileEditor`，根本不挂这套 dock。
     *
     * <p><b>但"没白屏"是巧合不是判据</b>：它依赖"单栏条件恰好随 dock 关闭而消失"。所以不变量照样
     * 挪到派生（`effectiveActiveColumn`），并在这里钉两条**今天能测**的判据：
     * ① 收起后不白屏且右栏确实不渲染；② <b>用户的栏偏好不被抹掉</b>（`activeColumn` 仍是 right，
     * 上一版 `collapseDock` 会把它写成 main ⇒ 这两条就是那个回归的哨兵）。</p>
     */
    it("收起右栏后不白屏，且用户的栏偏好不被抹掉（Lead 20:10 评审）", async () => {
        setViewport(900);
        seedWideLayout({
            dockTabs: ["files"],
            activeDockTab: "files",
            dockCollapsed: false,
            activeColumn: "right",
        });
        const wrapper = mountWorkbench();
        await flushPromises();

        expect(wrapper.findAll('[data-testid="workspace-file-tree"]')).toHaveLength(1);

        // (a) task-88 ③ 之后旧路径已拆除：工具栏 files 再按一次只是聚焦（不再是收起），
        // 右栏仍在 —— 收起改走行尾开合图标（D-1829 关心的「绕过 collapseDock 的收起」只剩这一条，
        // 它写的就是 dockCollapsed，不碰 activeColumn）。
        await openPanel(wrapper, "files");
        await flushPromises();
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);

        await wrapper.get('[data-testid="workspace-dock-toggle"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(false);
        // 正文非空：中栏本体在 DOM 里且可见（若哪天桌面形态又能把中栏藏掉，这里就是白屏线）。
        expect(wrapper.get("[data-main-hidden]").isVisible()).toBe(true);
        expect(wrapper.get("[data-main-hidden]").attributes("data-main-column-visible")).toBe(
            "true",
        );
        // 偏好留着：上一版在 collapseDock 里写 activeColumn='main'，这条会红。
        await expectStored(() => expect(storedLayout().activeColumn).toBe("right"));

        // (c) 再开回来 ⇒ 回到右栏（偏好回来了，不是 main）。
        await wrapper.get('[data-testid="workspace-dock-toggle"]').trigger("click");
        await flushPromises();
        expect(wrapper.findAll('[data-testid="workspace-file-tree"]')).toHaveLength(1);
    });

    it("关掉最后一个页签也不白屏、也不改写偏好（Lead 点的第二处绕过）", async () => {
        setViewport(900);
        seedWideLayout({
            dockTabs: ["files"],
            activeDockTab: "files",
            dockCollapsed: false,
            activeColumn: "right",
        });
        const wrapper = mountWorkbench();
        await flushPromises();

        // (b) 关掉最后一个页签：dockOpen 变 false 的**另一条**路径（closeDockTab）。
        await wrapper.get('[data-testid="dock-tab-close-files"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(false);
        expect(wrapper.get("[data-main-hidden]").isVisible()).toBe(true);
        await expectStored(() => expect(storedLayout().activeColumn).toBe("right"));

        // 重开 files ⇒ 又回到右栏。
        await openPanel(wrapper, "files");
        await flushPromises();
        expect(wrapper.findAll('[data-testid="workspace-file-tree"]')).toHaveLength(1);
    });

    it("D5（形态不变式）：同一视口连开三次读数完全一致，且文件树面板恒 1 个", async () => {
        // Lead 2026-11-17：同视口 × 3 次开场 ⇒ 形态必须一致（否则「首启看着对、重进就变」）。
        setViewport(900);
        seedWideLayout({
            dockTabs: ["files"],
            activeDockTab: "files",
            dockCollapsed: false,
            activeColumn: "right",
        });

        const readShape = async () => {
            const wrapper = mountWorkbench();
            await flushPromises();
            const shape = {
                dockModes: wrapper
                    .findAll('[data-testid="workspace-aux-panel"]')
                    .map((panel) => panel.attributes("data-dock-mode")),
                dockWidth: wrapper.get('[data-testid="workspace-aux-panel"]').attributes("style"),
                mainVisible: wrapper.get("[data-main-hidden]").isVisible(),
                treePanels: wrapper.findAll('[data-testid="workspace-file-tree"]').length,
                railPanels: wrapper.findAll('[data-testid="workspace-file-rail"]').length,
            };
            wrapper.unmount();
            return shape;
        };

        const first = await readShape();
        expect(await readShape()).toEqual(first);
        expect(await readShape()).toEqual(first);
        // 「恒 1 个」：两条渲染路径（dockview 壳 / 手写 #files）合计也只能有一个树面板。
        expect(first.treePanels).toBe(1);
        expect(first.railPanels).toBe(0);
        expect(first.dockModes).toEqual(["pinned"]);
    });
});

describe("WorkspaceWorkbench dock Escape（task-94 S1 之后的语义）", () => {
    function escapeFrom(target: EventTarget = window): void {
        target.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape", bubbles: true }));
    }

    it("does not roll up a pinned dock on Escape", async () => {
        // 浮窗退场后「Esc 关浮窗」这条规则一起退场：pinned 右栏是用户的持久选择，Esc 不该关它。
        seedDesktopDock({ dockTabs: ["monitor"], activeDockTab: "monitor", dockCollapsed: false });
        const wrapper = mountWorkbench();
        await flushPromises();
        expect(
            wrapper.get('[data-testid="workspace-aux-panel"]').attributes("data-dock-mode"),
        ).toBe("pinned");

        escapeFrom();
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);
        await expectStored(() => expect(storedLayout().dockCollapsed).toBe(false));
    });

    it("ignores Escape typed inside a field", async () => {
        const wrapper = mountWorkbench();
        await flushPromises();
        await openPanel(wrapper, "code");

        const field = document.createElement("input");
        document.body.appendChild(field);
        try {
            escapeFrom(field);
            await flushPromises();
            expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);
        } finally {
            field.remove();
            wrapper.unmount();
        }
    });

    it("leaves the dock open while a dialog owns Escape", async () => {
        const wrapper = mountWorkbench();
        await flushPromises();
        await openPanel(wrapper, "code");

        const backdrop = document.createElement("div");
        backdrop.setAttribute("data-testid", "modal-backdrop");
        document.body.appendChild(backdrop);
        try {
            escapeFrom();
            await flushPromises();
            expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);
        } finally {
            backdrop.remove();
            wrapper.unmount();
        }
    });
});
describe("WorkspaceWorkbench dock policy (PLAN-0582 S3b P1-1 audit)", () => {
    it("keeps a dock the user explicitly re-opened open on the next mount", async () => {
        const first = mountWorkbench();
        await flushPromises();
        // Open the dock, close it, then open it again (all explicit user actions).
        await openPanel(first, "code");
        await first.get('[data-testid="workspace-aux-close"]').trigger("click");
        await openPanel(first, "code");
        await expectStored(() => expect(storedLayout().dockCollapsed).toBe(false));
        first.unmount();

        // A fresh mount must honour the stored state instead of a dismissal latch.
        const second = mountWorkbench();
        await flushPromises();
        expect(second.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);
        second.unmount();
    });
});

// PLAN-0623 U1：参与者面板按**会话**挂载，与 monitor 同构；tab 默认不打开。
describe("WorkspaceWorkbench participants tab (PLAN-0623 U1)", () => {
    it("does not open the participants tab by itself", async () => {
        const wrapper = mountWorkbench();
        await flushPromises();

        expect(wrapper.find('[data-testid="dock-tab-members"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="session-participants-panel"]').exists()).toBe(false);
        // 持久化里也不会被写入（默认 dockTabs 为空。
        expect(storedLayout().dockTabs ?? []).not.toContain("members");
        wrapper.unmount();
    });

    it("does not expose session-scoped right tabs when there is no session", async () => {
        seedWideLayout({
            dockCollapsed: false,
            dockTabs: ["members"],
            activeDockTab: "members",
            activeDockTabs: { main: null, right: "members" },
        });

        const wrapper = mountWorkbench({ sessionId: null });
        await flushPromises();

        expect(wrapper.find('[data-testid="dock-tab-members"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="session-participants-panel"]').exists()).toBe(false);
        wrapper.unmount();
    });
});

// BL-379：pagehide/visibilitychange 必须随实例成对移除。旧实现注册匿名闭包且永不移除 ⇒
// 每次挂载净增一对死监听器，把整棵已卸载组件（layout ref、writer、store 引用链）扣在
// window/document 上不可 GC。3 轮挂载-卸载后净存活必须为 0 —— 若实现丢了 remove 路径，
// 净存活 = 3，本用例红。spy 必须在 mount 前安装、finally 里 mockRestore，避免污染其他用例。
describe("WorkspaceWorkbench pagehide/visibilitychange listener pairing (BL-379)", () => {
    it("registers and removes pagehide/visibilitychange listeners pairwise across 3 mount cycles", () => {
        const addWindowListener = vi.spyOn(window, "addEventListener");
        const removeWindowListener = vi.spyOn(window, "removeEventListener");
        const addDocumentListener = vi.spyOn(document, "addEventListener");
        const removeDocumentListener = vi.spyOn(document, "removeEventListener");
        try {
            for (let round = 0; round < 3; round += 1) {
                const wrapper = mountWorkbench();
                wrapper.unmount();
            }

            const pagehideAdds = addWindowListener.mock.calls.filter(
                ([type]) => type === "pagehide",
            );
            const pagehideRemoves = removeWindowListener.mock.calls.filter(
                ([type]) => type === "pagehide",
            );
            const visibilityAdds = addDocumentListener.mock.calls.filter(
                ([type]) => type === "visibilitychange",
            );
            const visibilityRemoves = removeDocumentListener.mock.calls.filter(
                ([type]) => type === "visibilitychange",
            );
            expect(pagehideAdds).toHaveLength(3);
            expect(pagehideRemoves).toHaveLength(3);
            expect(visibilityAdds).toHaveLength(3);
            expect(visibilityRemoves).toHaveLength(3);
            // 净存活 0：没有 remove 路径时这里 = 3，抓的就是泄漏本体。
            expect(pagehideAdds.length - pagehideRemoves.length).toBe(0);
            expect(visibilityAdds.length - visibilityRemoves.length).toBe(0);
        } finally {
            addWindowListener.mockRestore();
            removeWindowListener.mockRestore();
            addDocumentListener.mockRestore();
            removeDocumentListener.mockRestore();
        }
    });
});

/**
 * D-1777/D-1778（task-65 A 段）：**树列的 splitter 机械已退场**。
 *
 * 用户 2026-11-17：「两栏各自是一个容器」「中栏容器有的组件右栏容器也都有」⇒ 树改为右栏容器的
 * `files` 面板，宽度 = 右栏 dock 宽；`tree-resizer` / `treeBridge` / `%` 换算 / 键盘步进一并删除
 *（PLAN-0753 T3 那套机械）。原用例锁的正是那套机械，这里改锁**它的不存在**与新的归属形态。
 */
describe("WorkspaceWorkbench 树列 splitter 退场（D-1777/D-1778）", () => {
    it("工作台行不再是 splitter group，树列把手与宽度气泡都不渲染", async () => {
        const wrapper = mountWorkbench();
        await flushPromises();
        expect(wrapper.find("[data-panel-group]").exists()).toBe(false);
        expect(wrapper.find('[data-testid="tree-resizer"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="tree-resize-bubble"]').exists()).toBe(false);
    });

    /**
     * **task-144 ③ 翻转本判据**（Lead 2026-11-17 批）。原判据是「折叠 = **右栏收成**
     * TREE_COLLAPSED_WIDTH 的 rail」，并显式断言 `workspace-aux-panel` 不渲染 —— 它钉住的
     * 正是「折叠树 ⇒ 整个右栏消失」这个回归：真浏览器实测（1920×1080，dockTabs=[files,monitor,code]）
     * 折叠后右栏行、`workspace-aux-panel`、`dock-active-panel` 全为 false，`dock-tab-code|monitor`
     * 命中 0 ⇒ monitor/code/changes 一并不可达。
     *
     * <p>现行语义：**折叠 = files 这个面板体收成 rail**，右栏与其余页签照常渲染；折叠**不回收列宽**，
     * 这是裁定接受的取舍（腾空间走单栏切换 task-94 S4，两件事不混）。</p>
     */
    it("折叠 = files 面板体收成 rail；右栏与其余页签照常渲染（task-144 ③）", async () => {
        seedWideLayout({
            treeCollapsed: true,
            treeWidth: 280,
            dockTabs: ["files", "monitor", "code"],
            activeDockTab: "files",
        });
        const wrapper = mountWorkbench();
        await flushPromises();

        // ① 折叠 ≠ 关闭：rail 仍在面板体里，宽度与展开键可断言。
        const rail = wrapper.get('[data-testid="workspace-file-rail"]');
        expect(rail.attributes("style")).toContain(`width: ${TREE_COLLAPSED_WIDTH}px`);
        expect(rail.find('[data-testid="workspace-tree-expand"]').exists()).toBe(true);

        // ② 折叠**不再**移走整栏：右栏行、dock 本体、其余页签全在（这就是 ③ 的判据本体）。
        expect(wrapper.find('[data-testid="workspace-aux-panel"]').exists()).toBe(true);
        expect(
            wrapper
                .get('[data-testid="workspace-container-tabs"][data-container="right"]')
                .exists(),
        ).toBe(true);
        expect(wrapper.find('[data-testid="dock-tab-monitor"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="dock-tab-code"]').exists()).toBe(true);

        // ③ 折叠的是树本体：它不渲染，且折叠不改存储宽度（PLAN-0582 §1.5-A）。
        expect(wrapper.find('[data-testid="workspace-file-tree"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="file-tree-stub"]').exists()).toBe(false);
        expect(storedLayout().dockTabs).toEqual(["files", "monitor", "code"]);
        expect(storedLayout().treeWidth).toBe(280);
        // 反向控制：换一个不存在的 testid 必须查不到（防「拿不到就判过」）。
        expect(wrapper.find('[data-testid="workspace-file-tree-absent"]').exists()).toBe(false);

        // ④ 折叠态仍能切到别的页签 —— 旧实现拿不到这条读数（整栏当时已经不在）。
        await wrapper.get('[data-testid="dock-tab-monitor"]').trigger("click");
        expect(wrapper.find('[data-testid="session-monitor-stub"]').exists()).toBe(true);
    });
});

/**
 * task-65 A 段（D-1777/D-1778，Lead 裁定 C1）：反转 task-353 判据① 的归属。
 *
 * 原判据：文件树必须在中栏容器（`workspace-center`）内。现在反过来 —— 树是**右栏容器**的
 * `files` 面板 ⇒ 祖先必须是 `workspace-aux-panel`，而 `workspace-center` 必须**查不到**。
 * 负控照旧：同一个节点换一个不存在的 testid 必须为 null（防「找不到就判过」）。
 */
describe("WorkspaceWorkbench 文件树归属右栏容器（D-1777/D-1778 反转 task-353）", () => {
    it("文件树在右栏容器内，且不再在中栏容器内", async () => {
        seedWideLayout();
        const wrapper = mountWorkbench();
        await flushPromises();

        const treeStub = wrapper.get('[data-testid="file-tree-stub"]').element;
        const aux = treeStub.closest('[data-testid="workspace-aux-panel"]');
        expect(aux, "文件树的 DOM 祖先里必须有右栏容器（D-1777）").not.toBeNull();
        expect(
            treeStub.closest('[data-testid="workspace-center"]'),
            "反转 task-353：树不再在中栏容器内（D-1777）",
        ).toBeNull();

        // 负控（恒绿防线）：同一个节点查一个不存在的 testid 必须为 null。
        expect(treeStub.closest('[data-testid="workspace-center-absent"]')).toBeNull();

        // 右栏容器行 = 容器级页签行（Q2：复用 dock tab 数据，不新造 IA）。
        expect(
            wrapper
                .get('[data-testid="workspace-container-tabs"][data-container="right"]')
                .exists(),
        ).toBe(true);

        // 中栏容器仍只容纳主区（树搬走后语义更干净）。
        const main = wrapper.get('[data-testid="workspace-main"]').element;
        expect(main.closest('[data-testid="workspace-center"]')).not.toBeNull();
    });
});

// ── task-1409（用户 2026-11-28 裁 (a)）：深链 `/workspace/{id}?agent=<pid>` 改指成员页 ──────
// dock 的 `agents` 页签已退役；成员页的合并成员列表是它的唯一宿主。深链不再动布局，
// 而是把 `?agent=` 带到 `/workspace/{id}/members`，由成员页展开该主体。
describe("WorkspaceWorkbench task-1409 deep link (?agent=) → members page", () => {
    const PRINCIPAL_ID = "12121212-1212-4212-8212-121212121212";

    it("redirects the principal to the members page instead of opening a dock tab", async () => {
        routeQuery.value = { agent: PRINCIPAL_ID };
        routerReplace.mockClear();
        const wrapper = mountWorkbench();
        await flushPromises();

        expect(routerReplace).toHaveBeenCalledWith({
            name: "workspace-members",
            params: { workspaceId: "workspace-1" },
            query: { agent: PRINCIPAL_ID },
        });
        // 布局不被深链改写：页签集合里不会出现（已被值域拒绝的）agents。
        expect(wrapper.find('[data-testid="dock-tab-agents"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="agents-panel-stub"]').exists()).toBe(false);
    });

    it("without the query nothing is redirected", async () => {
        routerReplace.mockClear();
        const wrapper = mountWorkbench();
        await flushPromises();

        expect(routerReplace).not.toHaveBeenCalled();
        expect(wrapper.find('[data-testid="agents-panel-stub"]').exists()).toBe(false);
    });

    it("the deep-link decision is a pure predicate: only a non-empty principal redirects", () => {
        // 抽成纯函数才有一条能咬住的用例（D-1046：不会红的判据等于没有判据）。
        expect(shouldRedirectAgentDeepLink(PRINCIPAL_ID)).toBe(true);
        expect(shouldRedirectAgentDeepLink(null)).toBe(false);
    });
});

// ── task-158：焦点是「谁占满这一行」，不是「这一行多宽」────────────────────────────────────
//
// 缺陷本体（2026-11-17 实测，1440 档）：focus 时组件把挤压 demand 发布成 null，模型整段提前返回
// ⇒ 连**导航面板让位**一起撤销（那是行宽分配，与主列可见性无关）⇒ 导航从 57.03 回涨到 337.39
// （+280.36），被「放大」的右栏反而窄了同样多（1316.97 → 1036.61）。判据（卡面 §要做的事 1）：
// 进 focus 后 workbench 不小于进之前，**导航面板宽度不变**。
//
// 为什么这条用例能咬住：jsdom 无布局引擎量不到像素（先例 layouts/__tests__/AppLayout.spec.ts:191-197），
// 但挤掉的那 280px 是**模型输出**（`navYielded`/`navPanelWidth`）而不是像素 —— 模型输入里 jsdom 唯一的
// 缺口是 `chromeOverheadMeasured`（没有 ResizeObserver ⇒ 恒 0），所以在 jsdom 里挑一个**同样会触发让位**
// 的视口（1280：1280 − 56 − 260 − 360 = 604 < 720 舒适线）就能把「焦点不该改这些输出」钉住。
// 像素级份额由 e2e/mock/task81-focus-share.spec.ts 断；本组只断机制。
describe("WorkspaceWorkbench task-158 (focus must not re-allocate the row)", () => {
    /** 用**真实** owner 挂载：焦点是否改变模型输出，只有真 owner 才看得见。 */
    function mountWithRealLayout() {
        const isMobile = ref(false);
        const globalLayout = createGlobalLayoutState();
        const owner = useWorkspaceLayout({ isMobile, globalLayout: globalLayout as never });
        const wrapper = mount(WorkspaceWorkbench, {
            props: {
                workspaceId: "workspace-1",
                sessionId: "session-1",
                isMobile: false,
            },
            global: {
                plugins: [i18n],
                stubs,
                provide: { [WORKSPACE_LAYOUT_KEY as unknown as string]: owner },
            },
        }) as VueWrapper;
        mountedWrappers.push(wrapper);
        return { wrapper, owner };
    }

    it("keeps the nav yield (and the row width) across focus — 1280 档，修复前让位被撤销", async () => {
        setViewport(1280);
        seedWideLayout({ dockTabs: ["files"], activeDockTab: "files", dockCollapsed: false });
        const { wrapper, owner } = mountWithRealLayout();
        await flushPromises();

        // task-1513：右栏宽度决策不再驱动导航让位；1280 档导航仍按 clamp 后的宽度渲染。
        expect(owner.navYielded.value).toBe(false);
        const navAsked = clampNavWidthForViewport(280, 1280),
            rowWidth = 1280 - RAIL_WIDTH - navAsked;
        expect(owner.navPanelWidth.value).toBe(navAsked);
        expect(owner.squeeze.value.mainWidth).toBe(rowWidth - 360);
        const beforeMain = owner.squeeze.value.mainWidth,
            beforePanel = owner.navPanelWidth.value;
        const floorHintCalls = toastInfo.mock.calls.length;

        await wrapper.get('[data-testid="dock-focus-toggle"]').trigger("click");
        await flushPromises();

        // 焦点态与常态同一条行宽分配：导航不让位，宽度不变。
        expect(owner.navYielded.value).toBe(false);
        expect(owner.navPanelWidth.value).toBe(beforePanel);
        expect(owner.squeeze.value.mainWidth).toBe(beforeMain);
        // 行宽分配不变 ⇒ 工作台行宽（模型侧入口）也不变；焦点不重复制造破线提示。
        expect(toastInfo).toHaveBeenCalledTimes(floorHintCalls);
    });

    it("also keeps it at 1920 (the control group: the nav never yields either way)", async () => {
        setViewport(1920);
        seedWideLayout({ dockTabs: ["files"], activeDockTab: "files", dockCollapsed: false });
        const { wrapper, owner } = mountWithRealLayout();
        await flushPromises();

        expect(owner.navYielded.value).toBe(false);
        const beforePanel = owner.navPanelWidth.value,
            beforeMain = owner.squeeze.value.mainWidth;
        expect(beforePanel).toBe(clampNavWidthForViewport(280, 1920));

        await wrapper.get('[data-testid="dock-focus-toggle"]').trigger("click");
        await flushPromises();

        expect(owner.navPanelWidth.value).toBe(beforePanel);
        expect(owner.squeeze.value.mainWidth).toBe(beforeMain);
    });
});

describe("WorkspaceWorkbench · task-1738 会话级页签", () => {
    function registerSessionTab(label: string): () => void {
        const id = "session:session-1:chat";
        return registerWorkspaceTabBar({
            tabs: computed(() => [
                { id, label, closable: true, testid: "workspace-tab-session-session-1" },
            ]),
            activeId: computed(() => id),
            select: () => undefined,
            close: () => undefined,
        });
    }

    function releaseSessionTab(release: () => void): void {
        release();
        const clear = registerWorkspaceTabBar({
            tabs: computed(() => []),
            activeId: computed(() => null),
            select: () => undefined,
            close: () => undefined,
        });
        clear();
    }

    it("uses the generic Chat label for a single page tab", async () => {
        const release = registerSessionTab("Session Alpha");
        try {
            const wrapper = mountWorkbench();
            await flushPromises();
            expect(
                wrapper
                    .get('[data-testid="workspace-container-tab-main-session:session-1:chat"]')
                    .text(),
            ).toBe("Chat");
        } finally {
            releaseSessionTab(release);
        }
    });

    it("keeps the real page label once another main tab is open", async () => {
        const release = registerSessionTab("Session Alpha");
        try {
            expect(workspaceTabBarState().tabs.value.map((tab) => tab.label)).toEqual([
                "Session Alpha",
            ]);
            patchTabSessionView("user-1", "workspace-1", "session-1", {
                mainTabs: ["session:session-1:chat", "pane:main:code"],
                activeMainTab: "pane:main:code",
                rightTabs: [],
                activeRightTab: null,
                dockCollapsed: true,
            });
            const wrapper = mountWorkbench();
            await flushPromises();
            expect(
                wrapper
                    .get('[data-testid="workspace-container-tab-main-session:session-1:chat"]')
                    .text(),
            ).toBe("Session Alpha");
        } finally {
            releaseSessionTab(release);
        }
    });

    it("无会话时主区不渲染会话页签", async () => {
        seedDesktopDock();
        const wrapper = mountWorkbench({ sessionId: null });
        await flushPromises();

        expect(mainTabIds(wrapper)).toEqual([]);
        expect(
            wrapper
                .find('[data-testid="workspace-container-tab-main-session:session-1:chat"]')
                .exists(),
        ).toBe(false);
    });

    it("workspace 快照只作投影，不向新会话回放其他会话页签", async () => {
        seedDesktopDock({
            openTabs: ["session:session-2:chat"],
            dockTabs: ["pane:main:code"],
            activeDockTab: null,
            activeDockTabs: { main: "pane:main:code", right: null },
        });
        const wrapper = mountWorkbench();
        await flushPromises();

        expect(mainTabIds(wrapper)).toEqual(["session:session-1:chat"]);
        expect(
            wrapper.find('[data-testid="workspace-container-tab-main-pane:main:code"]').exists(),
        ).toBe(false);
        await expectStored(() =>
            expect(storedMainScope().tabs).toEqual(["session:session-1:chat"]),
        );
    });

    it("两个会话交替恢复各自的主区页签，不串到另一个会话", async () => {
        seedDesktopDock();
        const wrapper = mountWorkbench();
        await flushPromises();
        const workbench = wrapper.vm as unknown as {
            openDockTab: (id: string) => void;
        };

        workbench.openDockTab("pane:main:code");
        await flushPromises();
        await expectStored(() =>
            expect(storedMainScope().tabs).toEqual(["session:session-1:chat", "pane:main:code"]),
        );

        await wrapper.setProps({ sessionId: "session-2" });
        await flushPromises();
        expect(mainTabIds(wrapper)).toEqual(["session:session-2:chat"]);
        expect(
            wrapper.find('[data-testid="workspace-container-tab-main-pane:main:code"]').exists(),
        ).toBe(false);
        await expectStored(() =>
            expect(storedMainScope("workspace-1", "session-2").tabs).toEqual([
                "session:session-2:chat",
            ]),
        );

        workbench.openDockTab("pane:main:changes");
        await flushPromises();
        await expectStored(() =>
            expect(storedMainScope("workspace-1", "session-2").tabs).toEqual([
                "session:session-2:chat",
                "pane:main:changes",
            ]),
        );

        await wrapper.setProps({ sessionId: "session-1" });
        await flushPromises();
        expect(mainTabIds(wrapper)).toEqual(["session:session-1:chat", "pane:main:code"]);
        expect(
            wrapper
                .get('[data-testid="workspace-container-tab-main-pane:main:code"]')
                .attributes("aria-selected"),
        ).toBe("true");
    });

    it("同会话 main↔right 互拖保持，会话仓库同步更新", async () => {
        seedDesktopDock();
        const wrapper = mountWorkbench();
        await flushPromises();
        (wrapper.vm as unknown as { openDockTab: (id: string) => void }).openDockTab(
            "pane:main:code",
        );
        await flushPromises();

        containerRow(wrapper, "main").vm.$emit("tab-drop", {
            id: "pane:main:code",
            targetContainer: "right",
            targetId: null,
            before: false,
        });
        await flushPromises();

        expect(mainTabIds(wrapper)).toEqual(["session:session-1:chat"]);
        await expectStored(() => {
            expect(storedMainScope().tabs).toEqual(["session:session-1:chat"]);
            expect(storedRightScope().tabs).toEqual(["pane:right:code"]);
        });

        containerRow(wrapper, "right").vm.$emit("tab-drop", {
            id: "pane:right:code",
            targetContainer: "main",
            targetId: null,
            before: false,
        });
        await flushPromises();

        expect(mainTabIds(wrapper)).toEqual(["session:session-1:chat", "pane:main:code"]);
        await expectStored(() => {
            expect(storedMainScope().tabs).toEqual(["session:session-1:chat", "pane:main:code"]);
            expect(storedRightScope().tabs).toEqual([]);
        });
    });

    it("刷新后从 tab-private sessionStorage 恢复主区页签", async () => {
        seedDesktopDock();
        const first = mountWorkbench();
        await flushPromises();
        (first.vm as unknown as { openDockTab: (id: string) => void }).openDockTab(
            "pane:main:code",
        );
        await flushPromises();
        await expectStored(() => {
            expect(storedMainScope().tabs).toContain("pane:main:code");
            expect(storedMainScope().activeId).toBe("pane:main:code");
        });
        expect(localStorage.getItem("xihe-layout-session-main:workspace-1:session-1")).toBeNull();
        expect(localStorage.getItem("xihe-layout-session-right:workspace-1:session-1")).toBeNull();
        first.unmount();

        const reloaded = mountWorkbench();
        await flushPromises();
        expect(mainTabIds(reloaded)).toEqual(["session:session-1:chat", "pane:main:code"]);
        expect(
            reloaded
                .get('[data-testid="workspace-container-tab-main-pane:main:code"]')
                .attributes("aria-selected"),
        ).toBe("true");
    });
});
