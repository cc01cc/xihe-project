import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { ref } from "vue";
import type { RouteLocationNormalizedLoaded } from "vue-router";
import { i18n } from "../../../../i18n";
import WorkspaceStatusBar from "../WorkspaceStatusBar.vue";

/**
 * 底部状态栏（task-312 建、**task-160 / S2a 搬到壳层并接面包屑**）。
 *
 * <p><b>本文件在 task-160 之后判什么</b>：</p>
 * <ol>
 *   <li>三态「实际是哪一态」可区分（D-1153：不是「元素存在」）；
 *   <li>读数**来自 store**（`useWorkspaceConnectionStore`），不是 props —— 这是「状态栏上移壳层」
 *       能成立的前提：页面把读数发布进 store，壳层只读；
 *   <li>面包屑整段在这里，且 `aria-current="page"` **全页只有一处**（导航行已按 task-160 去掉它）。</li>
 * </ol>
 */

const WORKSPACE_ID = "55555555-5555-4555-8555-555555555555";
const WORKSPACE_NAME = "演示工作区";

/** 路由必须是**响应式**对象：工作区切换会改 `params.workspaceId`，静态快照不会重算面包屑。 */
const routeState = vi.hoisted(() => ({
    routeName: "workspace-environment" as string,
    workspaceId: "55555555-5555-4555-8555-555555555555" as string,
}));

/** 响应式路由：切换工作区会改 `params.workspaceId`，静态快照不会重算面包屑。 */
const route = ref({
    name: routeState.routeName,
    params: { workspaceId: routeState.workspaceId },
    path: `/workbench/${routeState.workspaceId}/environment`,
    query: {},
});

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn<() => Promise<void>>(),
        replace: vi.fn<() => Promise<void>>(),
        beforeEach: vi.fn<() => void>(),
        afterEach: vi.fn<() => void>(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    RouterLink: { template: "<a><slot /></a>" },
    useRoute: () => route.value as unknown as RouteLocationNormalizedLoaded,
    useRouter: () => ({
        push: vi.fn<(to: string) => Promise<void>>(() => Promise.resolve()),
        resolve: (to: { name?: string; params?: Record<string, string> }) => ({
            href:
                to.name === "workbench-workspace"
                    ? `/workbench/${String(to.params?.workspaceId ?? "")}`
                    : `/workbench/${String(to.params?.workspaceId ?? "")}/${String(to.name)}`,
            name: to.name,
        }),
        getRoutes: () => [
            {
                name: "workbench-workspace",
                meta: {
                    workspacePage: {
                        id: "overview",
                        labelKey: "workspaceNav.overview",
                        order: 10,
                    },
                },
            },
            {
                name: "workspace-environment",
                meta: {
                    workspacePage: {
                        id: "environment",
                        labelKey: "workspaceNav.environment",
                        order: 20,
                    },
                },
            },
        ],
    }),
}));

async function mountBar() {
    const wrapper = mount(WorkspaceStatusBar, {
        global: {
            plugins: [i18n],
            stubs: { RouterLink: { template: "<a><slot /></a>" } },
        },
    });
    await flushPromises();
    return wrapper;
}

async function connectionStore() {
    const { useWorkspaceConnectionStore } = await import("../../../../stores/workspaceConnection");
    return useWorkspaceConnectionStore();
}

async function setAuthWorkspace(id: string, name: string) {
    const { useAuthStore } = await import("../../../../stores/auth");
    const auth = useAuthStore();
    auth.workspace = { id, name } as never;
}

function stateOf(wrapper: Awaited<ReturnType<typeof mountBar>>): string | null {
    return (
        wrapper
            .find('[data-testid="workspace-status-connection"]')
            .attributes("data-connection-state") ?? null
    );
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    sessionStorage.clear();
    vi.clearAllMocks();
    routeState.routeName = "workspace-environment";
    routeState.workspaceId = WORKSPACE_ID;
    route.value = {
        name: routeState.routeName,
        params: { workspaceId: routeState.workspaceId },
        path: `/workbench/${routeState.workspaceId}/environment`,
        query: {},
    };
    localStorage.setItem("xihe-token", "test-token");
    localStorage.setItem("xihe-user", JSON.stringify({ id: "u1" }));
});

describe("WorkspaceStatusBar 三态（task-312）", () => {
    it("三态各自渲染出**不同的** data-connection-state 与不同文案（不是「都渲染了」就算过）", async () => {
        const store = await connectionStore();
        const wrapper = await mountBar();

        store.publishConnection({ connected: false, connecting: true, error: null });
        await flushPromises();
        const connecting = stateOf(wrapper);
        const connectingText = wrapper.find('[data-testid="workspace-status-connection"]').text();

        store.publishConnection({ connected: true, connecting: false, error: null });
        await flushPromises();
        const connected = stateOf(wrapper);
        const connectedText = wrapper.find('[data-testid="workspace-status-connection"]').text();

        store.publishConnection({ connected: false, connecting: false, error: null });
        await flushPromises();
        const disconnected = stateOf(wrapper);
        const disconnectedText = wrapper.find('[data-testid="workspace-status-connection"]').text();

        // ① 取值互不相同 —— 能抓住「三态塌成一态」
        expect([connecting, connected, disconnected]).toEqual([
            "connecting",
            "connected",
            "disconnected",
        ]);
        // ② 文案也必须互不相同（属性不同、文案一样 = 用户看不出三态）
        expect(new Set([connectingText, connectedText, disconnectedText]).size).toBe(3);
        wrapper.unmount();
    });

    it("connecting 优先于 connected —— 重连中即使已连接为 true，也不能读成「已连接」", async () => {
        const store = await connectionStore();
        const wrapper = await mountBar();
        store.publishConnection({ connected: true, connecting: true, error: null });
        await flushPromises();
        expect(stateOf(wrapper)).toBe("connecting");
        wrapper.unmount();
    });

    it("读数来自 store 而不是 props：组件不声明任何 props（状态栏在壳层，壳层没有页面读数）", async () => {
        const store = await connectionStore();
        const wrapper = await mountBar();
        // task-81 P1-1 改断言：**原断言锁的是已废弃的语义**。
        // 改前「未发布 ⇒ disconnected」把两种不同原因压成同一个像是故障的读数：
        //   ①订阅了但断了（真故障）②本页根本没订阅（环境/资源/成员/设置页）。
        // 现在未发布 ⇒ **unsubscribed**（中性），这是修 P1-1 的**目的本身**，不是迁就新代码。
        // 这条断言仍然保留它的原判据「读数来自 store 而非 props」——下面 publishConnection 后
        // 变 connected 就是对那条判据的证明。
        expect(stateOf(wrapper)).toBe("unsubscribed");
        store.publishConnection({ connected: true, connecting: false, error: null });
        await flushPromises();
        expect(stateOf(wrapper)).toBe("connected");
        // 组件自身没有 props 声明：有 props 就说明还有第二条读数通道（= 两个 writer）
        expect((WorkspaceStatusBar as unknown as { props?: unknown }).props).toBeUndefined();
        wrapper.unmount();
    });
});

describe("WorkspaceStatusBar 面包屑（task-160 从导航行搬来）", () => {
    it('三段齐全：工作台 › 工作区名 › 当前页，且 aria-current="page" 全页只有一处', async () => {
        await setAuthWorkspace(WORKSPACE_ID, WORKSPACE_NAME);
        const wrapper = await mountBar();

        const middle = wrapper.find('[data-testid="workspace-breadcrumb-container"]');
        expect(middle.exists()).toBe(true);
        expect(middle.text()).toBe(WORKSPACE_NAME);

        const whole = wrapper.find('[data-testid="workspace-breadcrumb"]').text();
        expect(whole).toContain(i18n.global.t("sidebar.workbench"));
        expect(whole).toContain(WORKSPACE_NAME);
        expect(whole).toContain(i18n.global.t("workspaceNav.environment"));

        // 一页只能有一个「当前页」：面包屑末段（BreadcrumbPage 自带）占掉它，导航行不能再有。
        expect(wrapper.findAll('[aria-current="page"]').length).toBe(1);
        wrapper.unmount();
    });

    it("根段是全局模块「工作台」，不是泛称「工作区」；第二段才是当前工作区名", async () => {
        await setAuthWorkspace(WORKSPACE_ID, WORKSPACE_NAME);
        const wrapper = await mountBar();
        const items = wrapper.findAll('[data-slot="breadcrumb-item"]');
        const first = items.at(0);
        expect(first?.text()).toBe(i18n.global.t("sidebar.workbench"));
        expect(first?.text()).not.toBe(i18n.global.t("workspaceNav.workspaceContainer"));
        wrapper.unmount();
    });

    it("根段是可返回工作台选择器的动作，不是指向工作区根页的伪链接", async () => {
        await setAuthWorkspace(WORKSPACE_ID, WORKSPACE_NAME);
        const wrapper = await mountBar();
        const root = wrapper.get('[data-testid="workspace-breadcrumb-workbench"]');
        expect(root.element.tagName).toBe("A");
        expect(root.text()).toBe(i18n.global.t("sidebar.workbench"));
        expect(root.attributes("href")).toBe("/workspace");
        wrapper.unmount();
    });

    it("第二段是可返回当前工作区会话索引的真实链接，不与全局 picker 同址", async () => {
        await setAuthWorkspace(WORKSPACE_ID, WORKSPACE_NAME);
        const wrapper = await mountBar();
        const workspace = wrapper.get('[data-testid="workspace-breadcrumb-container"]');
        expect(workspace.element.tagName).toBe("A");
        expect(workspace.attributes("href")).toBe(`/workbench/${WORKSPACE_ID}`);
        expect(workspace.attributes("href")).not.toBe("/workspace");
        wrapper.unmount();
    });

    it("路由参数换成另一个工作区：面包屑第二段同步成新名字（不是旧工作区名）", async () => {
        await setAuthWorkspace(WORKSPACE_ID, WORKSPACE_NAME);
        const wrapper = await mountBar();
        const middle = wrapper.find('[data-testid="workspace-breadcrumb-container"]');
        expect(middle.text()).toBe(WORKSPACE_NAME);

        const otherId = "66666666-6666-4666-8666-666666666666";
        const otherName = "另一个工作区";
        // 面包屑的名字只认**路由参数对得上的那个工作区**：只改 `auth.workspace` 不改路由，
        // 地址栏仍是旧区，回退成 id 是设计（防止「地址是 A、面包屑写 B」）。
        routeState.workspaceId = otherId;
        // 就地改，不换对象：composable 在 mount 时已经持有这份对象，替换 `route.value`
        // 只会让计算属性继续读旧引用（这正是本条用例要抓的切换形态）。
        route.value.params.workspaceId = otherId;
        route.value.path = `/workbench/${otherId}/environment`;
        await setAuthWorkspace(otherId, otherName);
        await flushPromises();
        expect(middle.text()).toBe(otherName);
        wrapper.unmount();
    });

    /**
     * task-1796 改变了展示契约：具体会话必须有第三层「会话」，读者才能从路径读出
     * `工作台 > 工作区 > 会话`。路由表仍不给会话页 `meta.workspacePage`（它不该进入二级页签），
     * 第三层由状态栏按路由名补一个展示标签。判据也随之收紧为「三段且只有一个当前项」。
     */
    it("具体会话补出「工作台 > 工作区 > 会话」三段，且当前项唯一", async () => {
        await setAuthWorkspace(WORKSPACE_ID, WORKSPACE_NAME);
        routeState.routeName = "workbench-session";
        route.value.name = "workbench-session";
        const wrapper = await mountBar();

        const items = wrapper.findAll('[data-slot="breadcrumb-item"]');
        const whole = wrapper.find('[data-testid="workspace-breadcrumb"]').text();
        expect(items.length, "三段：工作台 › 工作区名 › 会话").toBe(3);
        expect(whole).toContain(i18n.global.t("sidebar.workbench"));
        expect(whole).toContain(WORKSPACE_NAME);
        expect(whole).toContain(i18n.global.t("workspaceNav.session"));
        expect(wrapper.findAll('[aria-current="page"]').length, "当前项唯一").toBe(1);
        expect(wrapper.find('[data-slot="breadcrumb-page"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("面包屑与读数同排：面包屑在状态栏容器内部（不是被搬到别处）", async () => {
        await setAuthWorkspace(WORKSPACE_ID, WORKSPACE_NAME);
        const wrapper = await mountBar();
        const bar = wrapper.find('[data-testid="workspace-status-bar"]');
        expect(bar.exists()).toBe(true);
        expect(bar.find('[data-testid="workspace-breadcrumb"]').exists()).toBe(true);
        wrapper.unmount();
    });
});

describe("WorkspaceStatusBar 读数的显示条件", () => {
    it("治理日志 tab 不显示“本页未订阅工作区文件事件”，其他设置 tab 仍显示", async () => {
        routeState.routeName = "workspace-settings";
        route.value.name = "workspace-settings";
        route.value.query = { tab: "audit" };
        const auditWrapper = await mountBar();

        expect(auditWrapper.find('[data-testid="workspace-status-connection"]').exists()).toBe(
            false,
        );
        expect(auditWrapper.find('[data-testid="workspace-breadcrumb"]').exists()).toBe(true);
        expect(auditWrapper.find('[data-testid="workspace-status-cp"]').exists()).toBe(true);
        auditWrapper.unmount();

        route.value.query = { tab: "config" };
        const configWrapper = await mountBar();
        expect(configWrapper.get('[data-testid="workspace-status-connection"]').text()).toBe(
            i18n.global.t("workspace.eventsUnsubscribed"),
        );
        configWrapper.unmount();
    });

    it("待审批 0 不渲染、>0 才渲染并显示数量", async () => {
        const { useAgentStore } = await import("../../../../stores/agent");
        const agent = useAgentStore();
        const wrapper = await mountBar();
        expect(wrapper.find('[data-testid="workspace-status-pending"]').exists()).toBe(false);

        agent.pendingApprovalSummaries = [{ sessionId: "s1", count: 3 }] as never;
        await flushPromises();
        const pending = wrapper.find('[data-testid="workspace-status-pending"]');
        expect(pending.exists()).toBe(true);
        expect(pending.text()).toContain("3");
        wrapper.unmount();
    });

    it("用量：无 run 不渲染；0 也是有效读数（不能因为 0 就隐藏）", async () => {
        const store = await connectionStore();
        const wrapper = await mountBar();
        expect(wrapper.find('[data-testid="workspace-status-usage"]').exists()).toBe(false);

        store.publishUsage(0, 0);
        await flushPromises();
        const usage = wrapper.find('[data-testid="workspace-status-usage"]');
        expect(usage.exists()).toBe(true);
        expect(usage.text()).toContain("0");
        wrapper.unmount();
    });
});

/**
 * 沙箱执行面读数（task-134 / DSD-1507 ②）：从会话头搬到底部状态栏。
 *
 * <p><b>判据</b>：只有 `windows-host`（direct_attach，无文件系统授权限制）常显警示读数；
 * `windows-mxc` / `docker` 的隔离是常态 ⇒ 节点**不渲染**（DOM 里不存在，可断言 count 0）。
 * 反例锚点：把条件写成「有 workspace 就渲染」或「任何执行面都渲染」，第二条用例立刻红。</p>
 */
describe("WorkspaceStatusBar 沙箱执行面（task-134 / DSD-1507 ②）", () => {
    async function setExecutionMode(mode: string | undefined) {
        const { useAuthStore } = await import("../../../../stores/auth");
        const auth = useAuthStore();
        auth.workspace = {
            id: WORKSPACE_ID,
            name: WORKSPACE_NAME,
            ...(mode ? { executionMode: mode } : {}),
        } as never;
    }

    it("windows-host ⇒ 常显警示读数（文案沿用 workspace.sandboxEnforcementShort）", async () => {
        await setExecutionMode("windows-host");
        const wrapper = await mountBar();

        const node = wrapper.find('[data-testid="workspace-status-sandbox"]');
        expect(node.exists()).toBe(true);
        expect(node.text()).toBe(i18n.global.t("workspace.sandboxEnforcementShort"));
        // 警示色是「你以为有沙箱、其实没有」的唯一视觉线索。
        expect(node.classes().join(" ")).toContain("text-amber-700");
        // 全文进 title/aria：行内只放短标签，不丢信息。
        expect(node.attributes("title")).toBe(i18n.global.t("workspace.sandboxEnforcement"));
        expect(node.attributes("aria-label")).toBe(i18n.global.t("workspace.sandboxEnforcement"));
        wrapper.unmount();
    });

    it("windows-mxc / docker / 未加载 ⇒ 不渲染（隔离是常态，占位是噪音）", async () => {
        for (const mode of ["windows-mxc", "docker", undefined]) {
            await setExecutionMode(mode);
            const wrapper = await mountBar();
            expect(
                wrapper.find('[data-testid="workspace-status-sandbox"]').exists(),
                `executionMode=${String(mode)} 不该渲染沙箱读数`,
            ).toBe(false);
            wrapper.unmount();
        }
    });

    it("连接态与沙箱读数同屏并存（一条派生链，不是两条来源）", async () => {
        await setExecutionMode("windows-host");
        const store = await connectionStore();
        const wrapper = await mountBar();
        store.publishConnection({ connected: true, connecting: false, error: null });
        await flushPromises();

        expect(stateOf(wrapper)).toBe("connected");
        expect(wrapper.find('[data-testid="workspace-status-sandbox"]').exists()).toBe(true);
        wrapper.unmount();
    });
});
