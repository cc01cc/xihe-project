import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ref } from "vue";
import { flushPromises, mount } from "@vue/test-utils";
import type { VueWrapper } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import type { Router } from "vue-router";
import WorkspaceWorkbench from "../WorkspaceWorkbench.vue";
import {
    WORKSPACE_LAYOUT_KEY,
    useWorkspaceLayout,
} from "../../../../composables/useWorkspaceLayout";
import { useAuthStore } from "../../../../stores/auth";
import { useGlobalRailState } from "../../../../components/sidebar/globalRailState";
import {
    __getWorkbenchTabModelForTests,
    __resetWorkbenchTabModelForTests,
} from "../workbench/useWorkbenchTabModel";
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
 * `useRoute()` 的 query 必须可改 —— 深链 `?agent=<pid>` 是**行为**，写死 `{}`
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
                // 会话配置容器页签的标签键；旧静态 context 页签的
                // panelContext 不在映射里。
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
                // 主列行尾开合图标；右栏「+」菜单/空态文案（本文件挂的是真 WorkspaceDock）。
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
                containerMain: "Main column",
                containerRight: "Right container",
                containerTabsLabelMain: "Main container tab row",
                containerTabsLabelRight: "Right container tab row",
                panelFiles: "Files",
                tabClose: "Close tab",
                toolbarMore: "More",
                importSource: "Import a workspace directory",
                noActiveFile: "No file selected",
                panelMembers: "Members",
                participantsEmptyNoSession: "Select a session to see its participants.",
                toggleMembers: "Toggle the participants panel",
                treeResize: "Resize the file tree",
            },
            sidebar: { newChat: "New chat", toolbarMore: "More" },
            auditPanels: { sessionTitle: "Audit" },
            common: { files: "Files" },
            files: { titleFiles: "Files" },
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
 * **本文件所有挂载都必须经此函数登记**，`afterEach` 统一 `unmount()`。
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
    // 宿主探测走 `document.getElementById`（Teleport 目标必须真在 document 里），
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

/**
 * 宽屏首启布局 = 右栏开着，files（目录树）面板在右栏容器里。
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
 * 打开右栏面板的**唯一入口** —— 主列行尾开合图标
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
        // 右栏「+」先建空白页签，面板选择在页签体内完成。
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
 * **视口只影响破不破 640 的提示，不改变形态**。桌面恒两栏（右栏恒渲染），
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
    // 清掉 toast 的**调用记录**。`not.toHaveBeenCalled()` 断的是"本用例没触发"，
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
 * 页签行的计数**只针对 dock** —— 容器页签行（树/内容）是独立的一层，
 * 用全页 `[role="tab"]` 数会把两层混在一起（本轮实测：四条用例各 +1，全部来自树容器行）。
 */
const DOCK_TAB = '[aria-label="Workbench panels"] [role="tab"]';

/**
 * 桌面单栏出口由「主列允许破 640」取代。
 *
 * <p>右栏永不转浮窗；主列允许破 640，首次破线给一次性提示（640 是自定底线；
 * 关 dock 否决 = pinned 静默失效）。桌面从此恒两栏；单栏只剩移动壳
 * （`isMobile`）一个入口。</p>
 */

// 参与者面板按**会话**挂载，与 monitor 同构；tab 默认不打开。

// pagehide/visibilitychange 必须随实例成对移除。若注册匿名闭包且永不移除 ⇒
// 每次挂载净增一对死监听器，把整棵已卸载组件（layout ref、writer、store 引用链）扣在
// window/document 上不可 GC。3 轮挂载-卸载后净存活必须为 0 —— 若实现丢了 remove 路径，
// 净存活 = 3，本用例红。spy 必须在 mount 前安装、finally 里 mockRestore，避免污染其他用例。

/**
 * **树列的 splitter 机械已不存在**。
 *
 * 用户 2026-11-17：「两栏各自是一个容器」「中栏容器有的组件右栏容器也都有」⇒ 树改为右栏容器的
 * `files` 面板，宽度 = 右栏 dock 宽；`tree-resizer` / `treeBridge` / `%` 换算 / 键盘步进一并删除
 *（那套机械不存在）。这里锁**它的不存在**与新的归属形态。
 */

/**
 * 判据① 的归属反转：树列不再是独立列。
 *
 * 原判据：文件树必须在中栏容器（`workspace-center`）内。现在反过来 —— 树是**右栏容器**的
 * `files` 面板 ⇒ 祖先必须是 `workspace-aux-panel`，而 `workspace-center` 必须**查不到**。
 * 负控照旧：同一个节点换一个不存在的 testid 必须为 null（防「找不到就判过」）。
 */

// ── 深链 `/workspace/{id}?agent=<pid>` 改指成员页 ──────
// dock 的 `agents` 页签已退役；成员页的合并成员列表是它的唯一宿主。深链不再动布局，
// 而是把 `?agent=` 带到 `/workspace/{id}/members`，由成员页展开该主体。

// ── 焦点是「谁占满这一行」，不是「这一行多宽」────────────────────────────────────
// 缺陷本体（2026-11-17 实测，1440 档）：focus 时组件把挤压 demand 发布成 null，模型整段提前返回
// ⇒ 连**导航面板让位**一起撤销（那是行宽分配，与主列可见性无关）⇒ 导航从 57.03 回涨到 337.39
// （+280.36），被「放大」的右栏反而窄了同样多（1316.97 → 1036.61）。判据：
// 进 focus 后 workbench 不小于进之前，**导航面板宽度不变**。
// 为什么这条用例能咬住：jsdom 无布局引擎量不到像素（先例 layouts/__tests__/AppLayout.spec.ts:191-197），
// 但挤掉的那 280px 是**模型输出**（`navYielded`/`navPanelWidth`）而不是像素 —— 模型输入里 jsdom 唯一的
// 缺口是 `chromeOverheadMeasured`（没有 ResizeObserver ⇒ 恒 0），所以在 jsdom 里挑一个**同样会触发让位**
// 的视口（1280：1280 − 56 − 260 − 360 = 604 < 720 舒适线）就能把「焦点不该改这些输出」钉住。
// 像素级份额由 e2e 的 focus-share 用例断；本组只断机制。

describe("WorkspaceWorkbench skeleton (part 1/3)", () => {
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
        // 树是右栏容器的 files 面板（不再是中栏里的独立列）。
        expect(wrapper.find('[data-testid="workspace-file-tree"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="file-tree-stub"]').exists()).toBe(true);
        // 面板入口 = 主列行尾的开合图标（工具栏图标不在）。
        expect(wrapper.find('[data-testid="workspace-dock-toggle"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="dock-tab-files"]').exists()).toBe(true);
        expect(
            wrapper
                .find('[data-testid="workspace-container-tabs"][data-container="right"]')
                .exists(),
        ).toBe(true);
    });

    it("uses the measured workbench width for the dock cap", async () => {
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

    it("唯一面板入口（行尾开合图标）钉在主列容器页签行、不在右栏子树内", async () => {
        // 为什么必须有这条：入口若是落在右栏子树里，折叠时整列不渲染 ⇒ 控件跟着消失，
        // 没有别的展开通道。所以它必须挂在**主列**页签行行尾。
        seedWideLayout();
        // 两处都要显式指定：`src/tests/setup.ts:17-19` 把 Teleport 全局换成 `<div><slot /></div>`
        // （要验"真的投进宿主"必须退掉它），而宿主探测读 `document`（不 attachTo 恒 false）。
        const wrapper = mountWorkbench({}, { attachTo: document.body, realTeleport: true });
        await flushPromises();
        await wrapper.vm.$nextTick();

        const host = wrapper.find(
            '[data-testid="workspace-container-tabs"][data-container="main"] #workspace-nav-actions',
        );
        expect(host.exists()).toBe(true);
        // 右栏折叠后开关必须仍在 ⇒ 宿主不得落在右栏子树。
        expect(wrapper.find('[data-container="right"] #workspace-nav-actions').exists()).toBe(
            false,
        );
        // 六簇退役后宿主留空，入口是同一行行尾的
        // 开合图标 —— 它必须落在主列页签行内，且**不得**出现在右栏子树里。
        const entry = wrapper.get(
            '[data-testid="workspace-container-tabs"][data-container="main"] [data-testid="workspace-dock-toggle"]',
        );
        expect(entry.attributes("aria-pressed")).toBeDefined();
        expect(
            wrapper.find('[data-container="right"] [data-testid="workspace-dock-toggle"]').exists(),
        ).toBe(false);
    });

    it("<1800 首启就带 files 页签，不是「树不在这个版本里」", async () => {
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
        // 旧的「哪颗图标亮着」读数已随图标退役；等价判据 = 右栏处于展开态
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

    it("opens the delegation DAG panel from the dock type picker", async () => {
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

    it("opens the session audit panel from the main-row audit entry", async () => {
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

    it("重复点已激活的面板图标只聚焦、不收起整列，收起走行尾开合图标", async () => {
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

    it("0 页签时展开右栏：空态 + 「+」都在，开合图标 aria-pressed 跟随", async () => {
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
        expect(wrapper.find('[data-testid="workspace-container-plus-right"]').exists()).toBe(true);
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
});
