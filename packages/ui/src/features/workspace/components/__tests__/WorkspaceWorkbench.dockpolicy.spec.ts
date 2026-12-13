import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ref } from "vue";
import { flushPromises, mount } from "@vue/test-utils";
import type { VueWrapper } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import { workbenchI18nMessages } from "./workbenchI18nFixture";
import type { Router } from "vue-router";
import WorkspaceWorkbench from "../WorkspaceWorkbench.vue";
import { shouldRedirectAgentDeepLink } from "../workspaceDockTabs";
import {
    RAIL_WIDTH,
    TREE_COLLAPSED_WIDTH,
    WORKSPACE_LAYOUT_KEY,
    clampNavWidthForViewport,
    useWorkspaceLayout,
} from "../../../../composables/useWorkspaceLayout";
import { useAuthStore } from "../../../../stores/auth";
import { useGlobalRailState } from "../../../../components/sidebar/globalRailState";
import { __resetWorkbenchTabModelForTests } from "../workbench/useWorkbenchTabModel";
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

describe("WorkspaceWorkbench dock policy", () => {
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

describe("WorkspaceWorkbench participants tab", () => {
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

describe("WorkspaceWorkbench pagehide/visibilitychange listener pairing", () => {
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

describe("WorkspaceWorkbench 树列 splitter 退场", () => {
    it("工作台行不再是 splitter group，树列把手与宽度气泡都不渲染", async () => {
        const wrapper = mountWorkbench();
        await flushPromises();
        expect(wrapper.find("[data-panel-group]").exists()).toBe(false);
        expect(wrapper.find('[data-testid="tree-resizer"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="tree-resize-bubble"]').exists()).toBe(false);
    });

    /**
     * **折叠 = 面板体收成 rail，不改右栏行**。判据是「折叠后
     * TREE_COLLAPSED_WIDTH 的 rail」，并显式断言 `workspace-aux-panel` 不渲染 —— 它钉住的
     * 正是「折叠树 ⇒ 整个右栏消失」这个回归：真浏览器实测（1920×1080，dockTabs=[files,monitor,code]）
     * 折叠后右栏行、`workspace-aux-panel`、`dock-active-panel` 全为 false，`dock-tab-code|monitor`
     * 命中 0 ⇒ monitor/code/changes 一并不可达。
     *
     * <p>现行语义：**折叠 = files 这个面板体收成 rail**，右栏与其余页签照常渲染；折叠**不回收列宽**，
     * 这是裁定接受的取舍（腾空间走单栏切换，两件事不混）。</p>
     */
    it("折叠 = files 面板体收成 rail；右栏与其余页签照常渲染", async () => {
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
                .find('[data-testid="workspace-container-tabs"][data-container="right"]')
                .exists(),
        ).toBe(true);
        expect(wrapper.find('[data-testid="dock-tab-monitor"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="dock-tab-code"]').exists()).toBe(true);

        // ③ 折叠的是树本体：它不渲染，且折叠不改存储宽度。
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

describe("WorkspaceWorkbench 文件树归属右栏容器", () => {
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
                .find('[data-testid="workspace-container-tabs"][data-container="right"]')
                .exists(),
        ).toBe(true);

        // 中栏容器仍只容纳主区（树搬走后语义更干净）。
        const main = wrapper.get('[data-testid="workspace-main"]').element;
        expect(main.closest('[data-testid="workspace-center"]')).not.toBeNull();
    });
});

describe("WorkspaceWorkbench deep link (?agent=) → members page", () => {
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
        // 抽成纯函数才有一条能咬住的用例（不会红的判据等于没有判据）。
        expect(shouldRedirectAgentDeepLink(PRINCIPAL_ID)).toBe(true);
        expect(shouldRedirectAgentDeepLink(null)).toBe(false);
    });
});

describe("WorkspaceWorkbench (focus must not re-allocate the row)", () => {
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

        // 右栏宽度决策不再驱动导航让位；1280 档导航仍按 clamp 后的宽度渲染。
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
