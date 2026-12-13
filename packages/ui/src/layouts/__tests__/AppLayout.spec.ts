import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createMemoryHistory, createRouter } from "vue-router";
import { createI18n } from "vue-i18n";
import { createPinia, setActivePinia } from "pinia";
import { api } from "../../composables/api";
import type * as apiModule from "../../composables/api";
import { useAuthStore } from "../../stores/auth";
import { useSessionStore } from "../../stores/session";
import { useWorkspaceConnectionStore } from "../../stores/workspaceConnection";
import { useWorkspaceStore } from "../../features/workspace/stores/workspace";
import {
    __resetSseSubscriberLimitForTests,
    reportSseSubscriberLimit,
} from "../../features/workspace/composables/sseSubscriberLimit";
import { NAV_WIDTH_MAX, NAV_WIDTH_MIN } from "../../composables/useWorkspaceLayout";
import { useGlobalRailState } from "../../components/sidebar/globalRailState";
import AppLayout from "../AppLayout.vue";

const layoutBackend = vi.hoisted(() => ({
    navWidth: null as number | null,
    revision: 0,
}));

vi.mock("../../composables/useUserLayout", async () => {
    const { ref } = await import("vue");
    return {
        useUserLayoutState: () => ({
            values: ref({
                navWidth: layoutBackend.navWidth,
                treeWidth: null,
                dockWidth: null,
                orgTreeWidth: null,
                sessionOrder: [],
                pinnedPanelViews: [],
                mainFloorHintShown: false,
            }),
            revision: ref(layoutBackend.revision),
            loading: ref(false),
            ready: ref(true),
            preview: (patch: { navWidth?: number | null }) => {
                if (typeof patch.navWidth === "number") {
                    layoutBackend.navWidth = patch.navWidth;
                    layoutBackend.revision += 1;
                }
            },
            commit: async () => undefined,
            saveNow: async () => undefined,
            flush: async () => undefined,
            reload: async () => undefined,
            reset: () => undefined,
            destroy: () => undefined,
            scope: () => ({ kind: "global" }),
        }),
    };
});

vi.mock("../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getPendingApprovals: vi.fn<typeof apiModule.api.getPendingApprovals>(),
            getWorkspace: vi.fn<typeof apiModule.api.getWorkspace>(),
            decideChatApproval: vi.fn<typeof apiModule.api.decideChatApproval>(),
            listDirectory: vi.fn<typeof apiModule.api.listDirectory>(),
        },
    };
});

const i18n = createI18n({
    legacy: false,
    locale: "en",
    messages: {
        en: {
            sidebar: {
                collapse: "Collapse navigation panel",
                empty: "No sessions",
                logout: "Logout",
                newChat: "New session",
                search: "Search sessions...",
                settings: "Settings",
                pendingApprovalBadge: "Pending approval",
                pendingApprovalBanner: "A session is waiting for approval",
                pendingApprovalCount: "items pending",
                pendingApprovalGoTo: "Review now",
                pendingApprovalLive: "Pending approval count updated",
                resize: "Resize navigation panel",
            },
            workspace: {
                sseSubscriberLimitTitle: "Live updates stopped.",
                sseSubscriberLimitHint: "Reload this page.",
                sseDisconnectedTitle: "Live updates are disconnected.",
                sseDisconnectedHint: "Retry or reload.",
                sseReconnectingTitle: "Switching the live-update connection.",
                sseReconnectingHint: "Live updates are reconnecting.",
                sseNoticeRetry: "Retry",
                tabBarAriaLabel: "Workbench navigation",
                tabChatFallback: "Chat",
                tabClose: "Close tab",
                tabBarLabel: "Workbench tabs",
                environmentState: "Environment",
                scheduledTasks: { nav: "Automations" },
                settingsTitle: "Workspace Settings",
            },
            common: { openNavigation: "Open navigation" },
            nav: { open: "Open navigation" },
        },
    },
});

function createTestRouter() {
    return createRouter({
        history: createMemoryHistory(),
        routes: [
            {
                path: "/workbench/:workspaceId/session/:sessionId",
                name: "workbench-session",
                component: { template: '<div data-testid="route-view" />' },
            },
            { path: "/workspace", component: { template: '<div data-testid="route-view" />' } },
            { path: "/workbench", component: { template: '<div data-testid="route-view" />' } },
            {
                path: "/workbench/:workspaceId",
                name: "workbench-workspace",
                component: { template: '<div data-testid="route-view" />' },
            },
        ],
    });
}

async function mountLayout(
    router: ReturnType<typeof createTestRouter>,
    path = "/workbench/workspace-1/session/current",
) {
    await router.push(path);
    await router.isReady();
    const wrapper = mount(AppLayout, {
        global: {
            plugins: [router, i18n],
            stubs: {
                Sidebar: {
                    name: "Sidebar",
                    props: ["open"],
                    emits: ["update:open"],
                    template: '<aside data-testid="sidebar-stub" />',
                },
                "router-view": { template: '<div data-testid="route-view" />' },
            },
        },
    });
    await flushPromises();
    return wrapper;
}

beforeEach(async () => {
    setActivePinia(createPinia());
    localStorage.clear();
    layoutBackend.navWidth = null;
    layoutBackend.revision = 0;
    // AppLayout 挂载时就会订阅 user-channel。本套用例考的是布局与审批 IA，
    // 所以这里把 `fetch` 停在一个**永不完结**的请求上：既不真的出网，也不触发退避重连定时器，
    // 输出里就不会混进与本套件无关的连接噪音（`AppLayoutUserChannel.spec.ts` 专测那条链路）。
    vi.stubGlobal(
        "fetch",
        vi.fn<typeof fetch>(() => new Promise<Response>(() => undefined)),
    );
    // `hydrateWorkspace` 不用
    // `/workspaces/current` 回填回退值，所以「已有 workspace」必须由 tab 上下文提供。
    // 本组用例考的是审批 banner/轮询，不是上下文解析 ⇒ 显式播种上下文即可，
    // 断言（banner 出现/计数/轮询次数/导航）一条未改。
    const { writeTabWorkspaceId } = await import("../../lib/workspaceContext");
    writeTabWorkspaceId("workspace-1");
    vi.clearAllMocks();
    vi.mocked(api.getPendingApprovals).mockResolvedValue([]);
    vi.mocked(api.getWorkspace).mockResolvedValue({ id: "workspace-1", name: "Workspace" });
    vi.mocked(api.listDirectory).mockResolvedValue({ entries: [] });
    __resetSseSubscriberLimitForTests();
    const auth = useAuthStore();
    auth.$patch({
        token: "token",
        user: { id: "user-1", email: "test@xihe.local" },
        workspace: { id: "workspace-1", name: "Workspace" },
    });
    // The global rail is a visibility prerequisite for the stored workbench nav.
    // These shell-geometry cases exercise the expanded nav panel, so seed the rail
    // open explicitly instead of depending on its product default (collapsed).
    useGlobalRailState().value = { open: true, width: 192 };
});

afterEach(() => {
    vi.unstubAllGlobals();
});

describe("AppLayout navigation IA (splitter panels)", () => {
    it("mounts a cold authenticated shell without hitting the auth TDZ", async () => {
        useAuthStore().$patch({
            token: "token",
            user: { id: "user-1", email: "test@xihe.local" },
            workspace: { id: "workspace-1", name: "Workspace" },
        });

        const wrapper = await mountLayout(createTestRouter());

        expect(wrapper.find("[data-panel-group]").exists()).toBe(true);
        expect(wrapper.find("main").exists()).toBe(true);
        expect(wrapper.find("main").attributes("style") ?? "").not.toContain("margin");
    });

    it("renders nav|main as splitter panels with the resize handle between them", async () => {
        const wrapper = await mountLayout(createTestRouter());

        // 壳的几何归 reka SplitterGroup —— 导航是 panel #1（aside 不再
        // fixed、main 不再用 margin 清位），main 是 panel #2，handle 是两项之间的
        // flex 项（`-ml-1` 抵消自身 4px ⇒ 主列起始位不变）。
        const group = wrapper.get("[data-panel-group]");
        expect(group.attributes("data-orientation")).toBe("horizontal");

        const panels = wrapper.findAll("[data-panel]");
        expect(panels.length).toBe(2);
        // `as-child`：导航面板**就是 aside 本身**（不另套一层 div），这也是像素几何
        // 与 `aside + fixed` 逐像素对齐的前提。
        expect(panels[0].element.tagName).toBe("ASIDE");
        expect(panels[0].attributes("data-testid")).toBe("sidebar-stub");
        expect(panels[1].find("main").exists()).toBe(true);
        // The expanded/collapsed transition is owned by the imperative bridge and
        // asserted in the stored-state and browser cases below. Here we only pin
        // the structural contract: a nav panel, a main panel, and a live handle.

        // 主列不由 margin-left 偏移（fixed aside + marginLeft 组合不存在）。
        expect(wrapper.get("main").attributes("style") ?? "").not.toContain("margin");

        // testid/aria 走 handle 的 fallthrough attrs（不 fork SplitterResizeHandle）。
        // data-panel-resize-handle-id 是桥接 keydown 路由的定位键：必须等于
        // AppLayout 的 NAV_RESIZE_HANDLE_ID（否则键盘纪律整条失效）。
        const handle = wrapper.get('[data-testid="sidebar-resizer"]');
        expect(handle.attributes("role")).toBe("separator");
        expect(handle.attributes("aria-orientation")).toBe("vertical");
        expect(handle.attributes("aria-label")).toBe("Resize navigation panel");
        expect(handle.attributes("data-panel-resize-handle-id")).toBe("nav-resize-handle");
        // aria-valuenow/min/max 的**标度所有权**：首帧是 fallthrough 的像素初值，
        // group 测量到几何后由 reka 用 0–100 百分比接管；首帧值见下一条用例。
    });

    it("gives both shell panels a percentage size so the nav cannot claim the row", async () => {
        const wrapper = await mountLayout(createTestRouter());
        const panels = wrapper.findAll("[data-panel]");
        const navSize = Number(panels[0].attributes("data-panel-size"));
        const mainSize = Number(panels[1].attributes("data-panel-size"));

        expect(Number.isFinite(navSize)).toBe(true);
        expect(Number.isFinite(mainSize)).toBe(true);
        expect(navSize + mainSize).toBeCloseTo(100, 0);
        expect(mainSize).toBeGreaterThan(navSize);
        expect(mainSize).toBeGreaterThan(50);
    });

    it("exposes the stored width as px aria range values on the first frame (fallthrough)", async () => {
        const router = createTestRouter();
        await router.push("/workbench/workspace-1/session/current");
        await router.isReady();
        const wrapper = mount(AppLayout, {
            global: {
                plugins: [router, i18n],
                stubs: {
                    Sidebar: { template: '<aside data-testid="sidebar-stub" />' },
                    "router-view": { template: '<div data-testid="route-view" />' },
                },
            },
        });

        // 测量前：fallthrough 绑定就是消费面看到的初值（像素标度，与手写 handle 一致）。
        const handle = wrapper.get('[data-testid="sidebar-resizer"]');
        expect(handle.attributes("aria-valuenow")).toBe("280");
        expect(handle.attributes("aria-valuemin")).toBe("220");
        expect(handle.attributes("aria-valuemax")).toBe("360");

        // 测量后：reka 的 useWindowSplitterPanelGroupBehavior 会 remove/set 这三个属性，
        // 生产环境里落成百分比标度（min/now/max 同标度自洽）。jsdom 无可测几何 ⇒ 该效果
        // 删掉后不再写；故此后只锁语义属性仍在，不锁测量后的标度（浏览器侧由 e2e/AB 核）。
        await flushPromises();
        expect(wrapper.get('[data-testid="sidebar-resizer"]').attributes("role")).toBe("separator");
    });

    /**
     * 跨页导航会把整块壳重新挂载。reka 首帧写的是最终 `flex-grow`，但如果面板
     * 无条件带 `transition-[flex-grow]`，浏览器会从 0 起算 ⇒ 主列先塌成几像素再爬回来；
     * 工作台在这段窗口内量一次几何就会记录成塌缩（用户看到 70/382px、刷新才恢复）。
     *
     * 抽象判据（不锁像素、不依赖 jsdom 布局）：**主列面板不得声明 flex-grow 过渡** ——
     * 壳的宽度动画只要存在，就会在某个重挂载时机从旧值（含 0）起算。宽度必须逐帧等于
     * 存储值，动画留给内层面板。
     */
    it("does not animate the shell splitter's flex-grow", async () => {
        const wrapper = await mountLayout(createTestRouter());
        const mainPanel = wrapper.findAll("[data-panel]")[1];
        expect(mainPanel.classes()).toContain("transition-none");
        expect(mainPanel.classes()).not.toContain("transition-[flex-grow]");
    });

    it("collapses the nav panel to the rail button when the stored state is closed", async () => {
        const wrapper = await mountLayout(createTestRouter());
        wrapper.findComponent({ name: "Sidebar" }).vm.$emit("update:open", false);
        await flushPromises();

        // R-D: 收起只发生在 panel 内（collapsible + collapsedSize = 56px rail），
        // 面板 data-state 是 reka 的折叠语义（defaultSize === collapsedSize）。
        const panels = wrapper.findAll("[data-panel]");
        expect(panels[0].attributes("data-state")).toBe("collapsed");
        // 收起时 handle 卸载（`v-if="!isMobile && open"`）。
        expect(wrapper.find('[data-testid="sidebar-resizer"]').exists()).toBe(false);
        // 主列仍然渲染（面板收起不等于主列退场）。
        expect(wrapper.find("main").exists()).toBe(true);
    });

    /**
     * 会话页要拿到「视口 − 顶栏」的有界高度，链路必须是真实的 flex 盒子。
     * `display:contents` 会让 `flex-1/min-h-0` 失效，`main` 不是 flex 列时子级拿不到剩余高度
     * —— 两者叠加就是 390×844 下 composer 被内容顶出视口（y=784.67 / bottom=976.99）。
     */
    it("keeps the route viewport a bounded flex column", async () => {
        const wrapper = await mountLayout(createTestRouter());
        const main = wrapper.get("main");
        expect(main.classes()).toContain("flex");
        expect(main.classes()).toContain("flex-col");

        const viewport = wrapper.get('[data-testid="workspace-route-viewport"]');
        expect(viewport.classes()).toContain("flex-1");
        expect(viewport.classes()).toContain("min-h-0");
        expect(viewport.classes()).toContain("flex-col");
        expect(viewport.classes()).not.toContain("contents");
    });

    it("renders the mobile drawer as a body-level layer outside the splitter", async () => {
        // 移动抽屉不能再留在 SplitterGroup 内：主面板的绘制层会压住 fixed 抽屉，
        // 链接虽然存在却收不到 click。这里锁结构：移动端只有一个 splitter panel
        // （主列），抽屉整体 Teleport 到 body，并由壳层统一开关遮罩。
        vi.stubGlobal("matchMedia", ((query: string) => ({
            matches: true,
            media: query,
            onchange: null,
            addEventListener: () => undefined,
            removeEventListener: () => undefined,
            addListener: () => undefined,
            removeListener: () => undefined,
            dispatchEvent: () => false,
        })) as unknown as typeof window.matchMedia);
        localStorage.setItem("xihe-global-rail", JSON.stringify({ open: false, width: 192 }));
        vi.resetModules();
        const { default: FreshAppLayout } = await import("../AppLayout.vue");
        const { default: FreshSidebar } = await import("../../components/sidebar/Sidebar.vue");
        const router = createTestRouter();
        await router.push("/workbench/workspace-1/session/current");
        await router.isReady();
        const wrapper = mount(FreshAppLayout, {
            attachTo: document.body,
            global: {
                plugins: [router, i18n],
                stubs: {
                    Sidebar: FreshSidebar,
                    "router-view": { template: '<div data-testid="route-view" />' },
                    teleport: false,
                },
            },
        });
        await flushPromises();

        // handle 在移动端卸载（抽屉不进 split）。
        expect(wrapper.find('[data-testid="sidebar-resizer"]').exists()).toBe(false);
        // 主列是唯一 splitter panel，独占整行。
        const panels = wrapper.findAll("[data-panel]");
        expect(panels.length).toBe(1);
        expect(panels[0].find("main").exists()).toBe(true);
        // 抽屉不在 wrapper 的 DOM 子树内，而是 Teleport 到 body 的顶层浮层。
        const layer = document.body.querySelector<HTMLElement>(
            '[data-testid="mobile-sidebar-layer"]',
        );
        expect(layer).not.toBeNull();
        expect(layer?.parentElement).toBe(document.body);
        expect(wrapper.get("[data-panel-group]").element.contains(layer)).toBe(false);
        expect(layer?.className).toContain("pointer-events-none");
        const aside = layer?.querySelector<HTMLElement>('[data-testid="sidebar"]');
        expect(aside).not.toBeNull();
        expect(aside?.getAttribute("aria-hidden")).toBe("true");
        const drawerPanel = aside?.querySelector<HTMLElement>('[data-testid="sidebar-panel"]');
        expect(drawerPanel?.getAttribute("style") ?? "").toContain("width:");

        await wrapper.get('[data-testid="mobile-sidebar-toggle"]').trigger("click");
        await flushPromises();
        expect(layer?.className).not.toContain("pointer-events-none");
        expect(aside?.getAttribute("aria-hidden")).toBeNull();
        expect(aside?.style.display).not.toBe("none");

        document.body
            .querySelector<HTMLElement>('[data-testid="mobile-sidebar-backdrop"]')
            ?.dispatchEvent(new MouseEvent("click", { bubbles: true }));
        await flushPromises();
        expect(layer?.className).toContain("pointer-events-none");
        expect(aside?.getAttribute("aria-hidden")).toBe("true");
        wrapper.unmount();
    });

    it("commits keyboard and double-click widths through the shell bridge", async () => {
        layoutBackend.navWidth = 340;
        layoutBackend.revision = 3;
        const wrapper = await mountLayout(createTestRouter());
        const readNavWidth = () => layoutBackend.navWidth;

        // 键盘纪律：ArrowRight = +16（夹到 220–360），一次按键恰一次存储写。
        await wrapper.get('[data-testid="sidebar-resizer"]').trigger("keydown", {
            key: "ArrowRight",
        });
        await flushPromises();
        expect(readNavWidth()).toBe(356);

        // 双击复位默认宽（280），同样只写一次。
        await wrapper.get('[data-testid="sidebar-resizer"]').trigger("dblclick");
        await flushPromises();
        expect(readNavWidth()).toBe(280);

        // Home/End 到边界。语义在 `useSplitterPanelBridge.ts:139`
        // 的统一入口 + `AppLayout.vue:119-120` 的映射（Home→MIN、End→MAX）—— dock 的同一对
        // 键早就有逐键断言（`WorkspaceDock.spec.ts:230-234`），共用实现必须两侧都测。
        // 数值引 `useWorkspaceLayout` 常量，不写字面量：改范围时这条会跟着一起动。
        await wrapper.get('[data-testid="sidebar-resizer"]').trigger("keydown", { key: "Home" });
        await flushPromises();
        expect(readNavWidth()).toBe(NAV_WIDTH_MIN);

        await wrapper.get('[data-testid="sidebar-resizer"]').trigger("keydown", { key: "End" });
        await flushPromises();
        expect(readNavWidth()).toBe(NAV_WIDTH_MAX);
    });
});

describe("AppLayout pending approval indicators", () => {
    it("renders the global banner for another session and navigates without deciding", async () => {
        vi.mocked(api.getPendingApprovals).mockResolvedValue([
            {
                sessionId: "other-session",
                workspaceId: "workspace-1",
                count: 2,
                oldestRequestedAt: "2026-09-14T12:00:00Z",
            },
        ]);
        const router = createTestRouter(),
            wrapper = await mountLayout(router);

        expect(wrapper.find('[data-testid="global-pending-approval-banner"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="global-pending-approval-banner"]').text()).toContain(
            "2",
        );
        expect(wrapper.find('[data-testid="pending-approval-live"]').attributes("aria-live")).toBe(
            "polite",
        );

        await wrapper.find('[data-testid="global-pending-approval-go-to"]').trigger("click");
        await flushPromises();

        expect(router.currentRoute.value.fullPath).toBe(
            "/workbench/workspace-1/session/other-session",
        );
        expect(api.decideChatApproval).not.toHaveBeenCalled();
    });

    it("does not render a global banner for the current session", async () => {
        vi.mocked(api.getPendingApprovals).mockResolvedValue([
            {
                sessionId: "current",
                workspaceId: "workspace-1",
                count: 1,
                oldestRequestedAt: "2026-09-14T12:00:00Z",
            },
        ]);
        const wrapper = await mountLayout(createTestRouter());

        expect(wrapper.find('[data-testid="global-pending-approval-banner"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="pending-approval-live"]').text()).toContain("1");
    });

    it("uses the session store current session for the workspace landing route", async () => {
        useSessionStore().selectSession("current");
        vi.mocked(api.getPendingApprovals).mockResolvedValue([
            {
                sessionId: "current",
                workspaceId: "workspace-1",
                count: 1,
                oldestRequestedAt: "2026-09-14T12:00:00Z",
            },
        ]);
        const wrapper = await mountLayout(createTestRouter(), "/workbench");

        expect(wrapper.find('[data-testid="global-pending-approval-banner"]').exists()).toBe(false);
    });

    it("uses the session store current session for workspace routes", async () => {
        useSessionStore().selectSession("current");
        vi.mocked(api.getPendingApprovals).mockResolvedValue([
            {
                sessionId: "current",
                workspaceId: "workspace-1",
                count: 1,
                oldestRequestedAt: "2026-09-14T12:00:00Z",
            },
        ]);
        const wrapper = await mountLayout(createTestRouter(), "/workbench/workspace-1");

        expect(wrapper.find('[data-testid="global-pending-approval-banner"]').exists()).toBe(false);
    });

    it("does not render a banner for zero-count summaries", async () => {
        vi.mocked(api.getPendingApprovals).mockResolvedValue([
            {
                sessionId: "other-session",
                workspaceId: "workspace-1",
                count: 0,
                oldestRequestedAt: "",
            },
        ]);
        const wrapper = await mountLayout(createTestRouter());

        expect(wrapper.find('[data-testid="global-pending-approval-banner"]').exists()).toBe(false);
    });

    /**
     * 真栈实测首屏 `GET /api/v1/approvals/pending` 两条 —— 第一条在 4 ms 后被 abort、
     * 第二条 1 453 ms 才回。发起方是 `AppLayout.vue` 里同拍互触发两个 watcher：
     * `watch(() => auth.currentWorkspaceId)` 先 `startPendingPolling()` 发第一条，
     * 紧接 `watch(() => [auth.user?.id, auth.currentWorkspaceId])` 的 `agentStore.reset()`
     * 把它 abort 掉再发第二条（abort 栈 `agent.ts:331` ← `AppLayout.vue:238`，实测 t=1269/1274）。
     * 两个 watcher 合并成一个之后，本用例钉住「同拍只发一次、且没有请求被半路 abort」。
     * 拆成两个 watcher 时本用例即红。
     */
    it("requests pending approvals once and never aborts it when the context arrives after mount", async () => {
        const auth = useAuthStore();
        // 真栈形态：AppLayout 先挂上，user 与 workspace 在同一拍里才到位（t=1269 的那条
        // `GET /approvals/pending` 就是这一拍发出的）。请求故意挂在途 —— 重复请求的真实形态是
        // 「第一条被 abort、第二条重发」，请求若先落地就看不到 abort。
        const signals: AbortSignal[] = [];
        let release: (value: never[]) => void = () => undefined;
        vi.mocked(api.getPendingApprovals).mockImplementation((signal?: AbortSignal) => {
            if (signal) signals.push(signal);
            return new Promise((resolve) => (release = resolve));
        });
        auth.$patch({ token: null, user: null, workspace: null });
        const wrapper = await mountLayout(createTestRouter());
        expect(api.getPendingApprovals).not.toHaveBeenCalled();

        auth.$patch({
            token: "token",
            user: { id: "user-1", email: "test@xihe.local" },
            workspace: { id: "workspace-1", name: "Workspace" },
        });
        await flushPromises();

        // 两个 watcher 同拍各动作一次：先发一条、再 `agentStore.reset()` 把它 abort 掉。
        expect(api.getPendingApprovals).toHaveBeenCalledTimes(1);
        expect(signals.map((signal) => signal.aborted)).toEqual([false]);
        release([]);
        await flushPromises();
        wrapper.unmount();
    });

    /**
     * 真栈 dev 首屏实测 `GET /approvals/pending` 出现两条
     * （t=251 与 t=255，间隔 4ms）—— 第一条来自 `onMounted` 的无条件 `startPendingPolling()`，
     * 那时 token 已在（`isAuthenticated` 只看 token，`stores/auth.ts:61`）、tab 工作区上下文也已从
     * localStorage 恢复，但 `/auth/me` 还没回 ⇒ `auth.user` 仍是 null。等 `/auth/me` 落地，
     * `watch(() => [auth.user?.id, auth.currentWorkspaceId])` 因 userId 变化再走一次
     * `agentStore.reset()` + 重发，第一条因此被 abort。本用例钉住「身份未解析时挂载不发首拉，
     * 由 watcher 补一次且不被 abort」。把 `AppLayout.vue` 的那行守卫改回无条件调用，本用例即红
     * （实测读数见证据 README「会咬住」一节）。
     */
    it("waits for the resolved identity before the first pending-approval fetch on mount", async () => {
        const auth = useAuthStore();
        const signals: AbortSignal[] = [];
        let release: (value: never[]) => void = () => undefined;
        vi.mocked(api.getPendingApprovals).mockImplementation((signal?: AbortSignal) => {
            if (signal) signals.push(signal);
            return new Promise((resolve) => (release = resolve));
        });
        // 挂载形态：token 与工作区上下文都在，只有 user 还没回（`/auth/me` 在途）。
        auth.$patch({ user: null });
        const wrapper = await mountLayout(createTestRouter());
        expect(api.getPendingApprovals).not.toHaveBeenCalled();

        auth.$patch({ user: { id: "user-1", email: "test@xihe.local" } });
        await flushPromises();

        expect(api.getPendingApprovals).toHaveBeenCalledTimes(1);
        expect(signals.map((signal) => signal.aborted)).toEqual([false]);
        release([]);
        await flushPromises();
        wrapper.unmount();
    });

    it("refreshes once on mount and once per conservative poll interval", async () => {
        vi.useFakeTimers();
        try {
            const wrapper = await mountLayout(createTestRouter());
            expect(api.getPendingApprovals).toHaveBeenCalledTimes(1);

            await vi.advanceTimersByTimeAsync(10_000);
            await flushPromises();
            expect(api.getPendingApprovals).toHaveBeenCalledTimes(2);
            wrapper.unmount();
        } finally {
            vi.useRealTimers();
        }
    });
});

describe("AppLayout SSE notice state", () => {
    it("does not label the first acquisition as reconnecting, then shows it only after a successful connection", async () => {
        const wrapper = await mountLayout(createTestRouter());
        const notice = () => wrapper.find('[data-testid="sse-subscriber-limit-notice"]');
        const connection = useWorkspaceConnectionStore();

        expect(notice().exists()).toBe(false);

        // 首次订阅：leader 从 acquiring 起步。此时没有“旧连接”可切换，不显示横幅。
        connection.publishConnection({ connected: false, connecting: true, error: null });
        await flushPromises();
        expect(notice().exists()).toBe(false);

        // 首次连接成功：无横幅。
        connection.publishConnection({ connected: true, connecting: false, error: null });
        await flushPromises();
        expect(notice().exists()).toBe(false);

        // 同一订阅周期内再次 connecting：这时才是真正的重连。
        connection.publishConnection({ connected: false, connecting: true, error: null });
        await flushPromises();
        expect(notice().exists()).toBe(true);
        expect(notice().attributes("data-state")).toBe("reconnecting");

        // 重连成功：横幅再次消失。
        connection.publishConnection({ connected: true, connecting: false, error: null });
        await flushPromises();
        expect(notice().exists()).toBe(false);

        // 首次连接失败仍必须显示真实断线告警。
        connection.reset();
        await flushPromises();
        connection.publishConnection({
            connected: false,
            connecting: false,
            error: "connection refused",
        });
        await flushPromises();
        expect(notice().exists()).toBe(true);
        expect(notice().attributes("data-state")).toBe("disconnected");

        wrapper.unmount();
    });
});

describe("AppLayout route-owned side effects", () => {
    it("loads the file tree only on the session route", async () => {
        const router = createTestRouter();
        const wrapper = await mountLayout(router, "/workbench/workspace-1");
        const workspace = useWorkspaceStore();
        useAuthStore().$patch({
            workspace: {
                id: "workspace-1",
                name: "Workspace",
                defaultWorkingRootId: "root-1",
                roots: [
                    {
                        id: "root-1",
                        alias: "main",
                        position: 0,
                        access: "write",
                        default: true,
                    },
                ],
            },
        });

        await workspace.loadTree();
        expect(api.listDirectory).not.toHaveBeenCalled();

        await router.push("/workbench/workspace-1/session/current");
        await flushPromises();
        await workspace.loadTree();
        expect(api.listDirectory).toHaveBeenCalledTimes(1);

        wrapper.unmount();
    });

    it("ignores a subscriber limit left behind by an inactive workspace", async () => {
        const router = createTestRouter();
        const wrapper = await mountLayout(router, "/workbench/workspace-2/session/current");
        const notice = () => wrapper.find('[data-testid="sse-subscriber-limit-notice"]');
        const connection = useWorkspaceConnectionStore();
        connection.publishConnection({ connected: true, connecting: false, error: null });
        await flushPromises();

        reportSseSubscriberLimit("WORKSPACE_EVENT_SUBSCRIBERS_LIMIT", "workspace:workspace-1");
        await flushPromises();
        expect(notice().exists()).toBe(false);

        reportSseSubscriberLimit("WORKSPACE_EVENT_SUBSCRIBERS_LIMIT", "workspace:workspace-2");
        await flushPromises();
        expect(notice().exists()).toBe(true);
        expect(notice().attributes("data-state")).toBe("limit");

        wrapper.unmount();
    });
});
