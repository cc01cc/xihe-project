import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { computed, ref } from "vue";
import { flushPromises, mount } from "@vue/test-utils";
import type { VueWrapper } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import { workbenchI18nMessages } from "./workbenchI18nFixture";
import type { Router } from "vue-router";
import WorkspaceWorkbench from "../WorkspaceWorkbench.vue";
import WorkspaceContainerTabs from "../WorkspaceContainerTabs.vue";
import {
    WORKSPACE_LAYOUT_KEY,
    useWorkspaceLayout,
} from "../../../../composables/useWorkspaceLayout";
import { useAuthStore } from "../../../../stores/auth";
import { useGlobalRailState } from "../../../../components/sidebar/globalRailState";
import { patchTabSessionView } from "../../../../composables/useTabWorkspaceView";
import {
    __getWorkbenchTabModelForTests,
    __resetWorkbenchTabModelForTests,
} from "../workbench/useWorkbenchTabModel";
import { registerWorkspaceTabBar, workspaceTabBarState } from "../workspaceTabBarContext";
import {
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
    messages: workbenchI18nMessages,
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

describe("WorkspaceWorkbench · 会话级页签", () => {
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
            patchTabSessionView(
                { userId: "user-1", workspaceId: "workspace-1", sessionId: "session-1" },
                {
                    mainTabs: ["session:session-1:chat", "pane:main:code"],
                    activeMainTab: "pane:main:code",
                    rightTabs: [],
                    activeRightTab: null,
                    dockCollapsed: true,
                },
            );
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
