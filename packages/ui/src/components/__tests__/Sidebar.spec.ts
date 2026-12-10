import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";
import { mount, flushPromises } from "@vue/test-utils";
import { setActivePinia, createPinia } from "pinia";
import { createI18n } from "vue-i18n";
import type { Router } from "vue-router";
import Sidebar from "../sidebar/Sidebar.vue";
import { i18n as appI18n } from "../../i18n";
import { useSessionStore } from "../../stores/session";
import { useAuthStore } from "../../stores/auth";
import { useAgentStore } from "../../stores/agent";
import { api } from "../../composables/api";
import WorkspaceSourceImportDialog from "../../features/workspace/components/WorkspaceSourceImportDialog.vue";

/**
 * D-1162 ③：夹具**必须读真源**。
 *
 * 旧版在这里手抄了一份 `sidebar` 文案副本，于是文案改名后本文件那几条断言**仍然全绿**
 * —— 它们测的是副本，不是产品文案。这比变红更糟：**红的会被修，绿的不会**。
 * 现改为直接取 `src/i18n` 的真源；产品文案一旦改名，这里必然跟着红。
 */
// task-365 B：左栏「工作区」区头的两个动作沿用 `workspace.*` 既有键（导入源 / 新建工作区），
// 所以夹具必须带上 workspace 分支 —— 否则裸键守卫（expectNoRawI18nKey）会在 mount 处红。
type LocaleBranch = {
    sidebar: Record<string, string>;
    settings: Record<string, string>;
    workspace: Record<string, string>;
    workspacePicker: Record<string, string>;
    workspaceNav: Record<string, unknown>;
    common: Record<string, unknown>;
};
const zhSource = appI18n.global.getLocaleMessage("zh-Hans") as unknown as LocaleBranch;

const messages = {
    "zh-Hans": {
        sidebar: zhSource.sidebar,
        settings: zhSource.settings,
        workspace: zhSource.workspace,
        workspacePicker: zhSource.workspacePicker,
        workspaceNav: zhSource.workspaceNav,
        common: zhSource.common,
    },
};

const { pushSpy, routeState } = vi.hoisted(() => ({
    pushSpy: vi.fn<Router["push"]>(),
    routeState: {
        params: {} as Record<string, string>,
        name: "workbench-session",
        path: "/workbench/ws-test/session/session-1",
    },
}));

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
    useRouter: () => ({ push: pushSpy }),
    useRoute: () => routeState,
}));

function mockAuth(workspaceId = "ws-test") {
    const auth = useAuthStore();
    auth.$patch({
        token: "mock-token",
        user: { id: "u-1", email: "tester@xihe.local" },
        workspace: { id: workspaceId, name: "Default Workspace" },
    });
    return auth;
}

// PLAN-0668：成功的 Session 详情响应必须包含 archived；列表摘要夹具不能冒充详情。
function stubSessionResponse(record: { id: string; title?: string; createdAt?: string }) {
    return {
        id: record.id,
        title: record.title ?? "New Chat",
        workspaceId: "ws-test",
        archived: false,
        createdAt: record.createdAt ?? new Date().toISOString(),
        updatedAt: record.createdAt ?? new Date().toISOString(),
    };
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    // BL-365：tab 工作区上下文存在 **sessionStorage**（`lib/workspaceContext.ts` 的 `xihe-workspace`），
    // 只清 localStorage 会让上一条用例的 `writeTabWorkspaceId("ws-late")` 漏到后续用例 ⇒
    // 组件"有工作区"，把「无工作区时不该 push」的断言打红（`--sequence.shuffle.tests` 稳定复现）。
    sessionStorage.clear();
    pushSpy.mockClear();
    vi.restoreAllMocks();
    routeState.name = "workbench-session";
    routeState.path = "/workbench/ws-test/session/session-1";
    routeState.params = {};
    //
    // task-352 / `D-1206`：左栏现在是「工作区分组 + 会话项」，它自己要两个取数面 ——
    // `GET /workspaces`（分组头）与按组拉会话。这里给一份最小夹具（当前工作区、零会话），
    // 需要别的数据的用例自己再 `vi.spyOn`（后设者优先）即可。
    vi.spyOn(api, "listWorkspaces").mockResolvedValue([
        { id: "ws-test", name: "Default Workspace" },
    ] as Awaited<ReturnType<typeof api.listWorkspaces>>);
    vi.spyOn(api, "getSessions").mockResolvedValue({
        sessions: [],
        workspace: null,
    } as Awaited<ReturnType<typeof api.getSessions>>);
    // task-373：左栏多了独立会话分组，它自己拉 `GET /sessions?scope=workspaceless`。
    // 不桩就会在 jsdom 里打真 fetch（相对 URL 无法解析）⇒ 满屏 TypeError 噪声，
    // 还会吃掉用例里 `mockResolvedValueOnce` 的顺序配额。独立会话面本身由
    // WorkspaceSessionGroups.standalone.spec.ts 与 mock e2e 覆盖，这里给合法空集。
    vi.spyOn(api, "getWorkspacelessSessions").mockResolvedValue({
        sessions: [],
        workspace: null,
    } as Awaited<ReturnType<typeof api.getWorkspacelessSessions>>);
});

const i18n = createI18n({
    legacy: false,
    locale: "zh-Hans",
    fallbackLocale: "zh-Hans",
    messages,
});

/**
 * task-173：Popover 的焦点行为（打开后输入框获焦 / Esc 后焦点回触发器）只能用
 * `document.activeElement` 断言，而 VTU 默认把组件挂到**游离**容器上 —— 游离元素
 * `focus()` 之后 `document.activeElement` 仍是 `<body>`（jsdom 只认文档内节点），
 * 那样的断言测的是挂载位置而不是行为。需要焦点的用例显式 attachTo body，并在 afterEach 卸干净。
 */
const attachedWrappers: { unmount: () => void }[] = [];

afterEach(() => {
    for (const wrapper of attachedWrappers.splice(0)) {
        wrapper.unmount();
    }
});

async function mountSidebar(
    props: Partial<{
        open: boolean;
        isMobile: boolean;
        width: number;
        forceCollapsed: boolean;
        resizing: boolean;
    }> = {},
    options: { attach?: boolean } = {},
) {
    const wrapper = mount(Sidebar, {
        props: {
            open: true,
            width: 280,
            isMobile: false,
            ...props,
        },
        attachTo: options.attach ? document.body : undefined,
        global: {
            plugins: [i18n],
            stubs: { Teleport: { template: "<div><slot /></div>" } },
        },
    });
    await flushPromises();
    if (options.attach) {
        attachedWrappers.push(wrapper);
    }
    return wrapper;
}

describe("Sidebar", () => {
    it("renders the workspace-group new-session entry as an icon-only control", async () => {
        mockAuth();
        const wrapper = await mountSidebar();
        const btn = wrapper.get('[data-testid="sidebar-workspace-group-new-ws-test"]');
        // 降级后**没有可见文字**（文字进 aria-label/title）⇒ 断言从「文字存在」换成「无文字 + 有可访问名」。
        expect(btn.text()).toBe("");
        expect(btn.attributes("aria-label")).toContain("Default Workspace");
        expect(btn.attributes("title")).toContain("Default Workspace");
        expect(btn.classes()).toContain("min-h-7");
        expect(btn.classes()).not.toContain("bg-primary");
        expect(btn.classes()).not.toContain("w-full");
    });

    it("workspace-group new session navigates to that workspace's session list", async () => {
        mockAuth();
        const spy = vi.spyOn(globalThis, "fetch");

        const wrapper = await mountSidebar();
        await wrapper.get('[data-testid="sidebar-workspace-group-new-ws-test"]').trigger("click");
        await flushPromises();

        expect(spy).not.toHaveBeenCalledWith(
            "/api/v1/sessions",
            expect.objectContaining({ method: "POST" }),
        );
        expect(pushSpy).toHaveBeenCalledWith({
            path: "/workbench/ws-test",
            query: { newChat: "1" },
        });
    });

    it("standalone session entry opens the create dialog instead of navigating", async () => {
        mockAuth();
        // 弹窗会取个人智能体候选；不桩就在 jsdom 里打真 fetch（相对 URL 噪声）。
        vi.spyOn(api, "listMyAgentPrincipals").mockResolvedValue([]);
        const wrapper = await mountSidebar();
        await wrapper.get('[data-testid="sidebar-workspace-actions"]').trigger("click");
        await flushPromises();

        const standaloneItem = wrapper.find('[data-testid="sidebar-new-chat-standalone"]');
        expect(standaloneItem.exists()).toBe(true);
        await standaloneItem.trigger("click");
        await flushPromises();

        // 独立会话不经过工作区路由，也不偷偷建会话（弹窗里选智能体后才建）。
        expect(pushSpy).not.toHaveBeenCalled();
        expect(wrapper.find('[data-testid="standalone-dialog"]').exists()).toBe(true);
    });

    it("offers an explicit in-app workspace picker entry from the header menu", async () => {
        mockAuth();
        const wrapper = await mountSidebar();
        await wrapper.get('[data-testid="sidebar-workspace-actions"]').trigger("click");
        await flushPromises();

        const switchWorkspace = wrapper.get('[data-testid="sidebar-all-workspaces"]');
        expect(switchWorkspace.text()).toContain(zhSource.sidebar.allWorkspaces);
        await switchWorkspace.trigger("click");
        await flushPromises();

        expect(pushSpy).toHaveBeenCalledWith("/workspace");
    });

    it("projects every global module into the mobile drawer with 44px targets", async () => {
        mockAuth();
        const wrapper = await mountSidebar({ isMobile: true });

        const expected = [
            ["workbench", "/workspace"],
            ["calendar", "/calendar"],
            ["notifications", "/notifications"],
            ["org-members", "/members"],
            ["resources", "/resources"],
            ["settings", "/settings"],
            ["scheduled-tasks", "/scheduled-tasks"],
        ] as const;
        for (const [id, href] of expected) {
            const link = wrapper.get(`[data-testid="sidebar-global-${id}"]`);
            expect(link.attributes("href")).toBe(href);
            expect(link.classes()).toContain("min-h-11");
        }
        await wrapper.get('[data-testid="sidebar-global-calendar"]').trigger("click");
        expect(pushSpy).toHaveBeenLastCalledWith("/calendar");
        await wrapper.get('[data-testid="sidebar-global-workbench"]').trigger("click");
        expect(pushSpy).toHaveBeenLastCalledWith("/workspace");
    });

    it("does not render a workspace-group new-session entry without workspace context", async () => {
        vi.spyOn(api, "listWorkspaces").mockResolvedValue([]);
        const auth = useAuthStore();
        auth.$patch({ token: "mock", user: { id: "u-1", email: "x@xihe.local" } });
        const wrapper = await mountSidebar();
        expect(wrapper.find('[data-testid="sidebar-workspace-group-new-ws-test"]').exists()).toBe(
            false,
        );
        expect(pushSpy).not.toHaveBeenCalled();
    });

    it("renders empty state when no sessions exist", async () => {
        mockAuth();
        const wrapper = await mountSidebar();
        expect(wrapper.text()).toContain("暂无会话");
    });

    it("renders created sessions without legacy time buckets", async () => {
        mockAuth();
        const store = useSessionStore(),
            spy = vi.spyOn(globalThis, "fetch");
        spy.mockResolvedValueOnce({
            ok: true,
            status: 201,
            json: () => Promise.resolve(stubSessionResponse({ id: "hdr-1" })),
        } as Response);
        await store.createSession("principal-test");
        spy.mockResolvedValueOnce({
            ok: true,
            status: 201,
            json: () => Promise.resolve(stubSessionResponse({ id: "hdr-2" })),
        } as Response);
        await store.createSession("principal-test");
        const wrapper = await mountSidebar();
        expect(wrapper.text()).toContain("New Chat");
        expect(wrapper.text()).not.toContain("今天");
    });

    it("no longer owns module entries: settings/logout moved to the global rail", async () => {
        mockAuth();
        const wrapper = await mountSidebar();
        // PLAN-0762 T2.1：设置 / 登出属于全局条（GlobalRail，App.vue 常驻），模块面板不再提供，
        // 避免「同一入口两处按钮」（DEV-011 按钮意义判据）。
        expect(wrapper.text()).not.toContain("设置");
        expect(wrapper.text()).not.toContain("退出登录");
    });

    it("shows the pending approval count on the matching session row", async () => {
        mockAuth();
        const sessions = useSessionStore();
        sessions.sessions.push({
            id: "pending-session",
            title: "Pending chat",
            createdAt: new Date().toISOString(),
            updatedAt: new Date().toISOString(),
        });
        const agent = useAgentStore();
        agent.pendingApprovalSummaries = [
            {
                sessionId: "pending-session",
                workspaceId: "ws-test",
                count: 3,
                oldestRequestedAt: new Date().toISOString(),
            },
        ];

        const wrapper = await mountSidebar();

        expect(wrapper.find('[data-testid="session-pending-badge"]').text()).toContain("3");
        expect(wrapper.find('[data-testid="session-pending-badge"]').text()).toContain("待审批");
    });

    it("renders a collapsed strip with an expand control when collapsed on desktop", async () => {
        mockAuth();
        const wrapper = await mountSidebar({ open: false });

        // PLAN-0762 T2.1：全局 rail 已提升到 App.vue 的全局层（GlobalRail），本组件不再自带
        // NavRail；桌面折叠态改渲染 56px 折叠条（宽度由壳层 splitter 的 collapsedSize 决定），
        // 「面板关闭后仍有可点的重新打开入口」这条 P-class 语义保持不变。
        expect(wrapper.find("aside").attributes("style")).toBeUndefined();
        expect(wrapper.find('[data-testid="nav-rail"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="sidebar-collapsed-strip"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="sidebar-expand"]').exists()).toBe(true);
        // 折叠态面板整块不渲染（v-else），不是渲染了再隐藏。
        expect(wrapper.find('[data-testid="sidebar-panel"]').exists()).toBe(false);
        expect(wrapper.find("aside").attributes("aria-hidden")).toBeUndefined();
        // handle 上移到壳层（两个 splitter panel 之间），不再挂载在 aside 内。
        expect(wrapper.find('[data-testid="sidebar-resizer"]').exists()).toBe(false);
    });

    it("collapses to a zero-width sheet on mobile", async () => {
        mockAuth();
        const wrapper = await mountSidebar({ isMobile: true, open: false });

        // 移动抽屉在 AppLayout 中 Teleport 到 body，并由壳层传 `mobileWidth`；
        // 直接挂载 Sidebar（未传 mobileWidth）时保持旧的 `width: 100%` 契约，不写 aside 宽度。
        expect(wrapper.find("aside").attributes("style")).toBeUndefined();
        expect(wrapper.find("aside").attributes("aria-hidden")).toBe("true");
        // PLAN-0762 T2.1：全局 rail 不在任何模块布局内（移动端也不渲染），移动端设置/工作台
        // 仍走各自的抽屉入口。
        expect(wrapper.find('[data-testid="global-rail"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="sidebar-collapsed-strip"]').exists()).toBe(false);
    });

    it("panel header is a section header, not a second copy of the workspace name (D-1229)", async () => {
        mockAuth();
        routeState.name = "workbench-session";
        routeState.path = "/workbench/ws-test/session/session-1";
        const wrapper = await mountSidebar();

        const header = wrapper.get('[data-testid="sidebar-workspaces-header"]');
        expect(header.text()).toContain(zhSource.sidebar.workspacesSection);
        // 三重冗余收敛：栏头不再复述工作区名，旧的「工作区名按钮」整体不存在。
        expect(header.text()).not.toContain("Default Workspace");
        expect(wrapper.find('[data-testid="sidebar-workspace"]').exists()).toBe(false);
        // 判据「左栏内工作区名只出现一次」：唯一那次在分组头里。
        const occurrences = wrapper.text().split("Default Workspace").length - 1;
        expect(occurrences).toBe(1);
        expect(wrapper.get('[data-testid="sidebar-workspace-group-ws-test"]').text()).toContain(
            "Default Workspace",
        );

        // 栏头承载**列表级**动作 + 折叠（折叠按钮仍在原位）。
        // task-1023：「新建工作区」是**一步直达**的常驻 32px 按钮；导入源在紧邻的 chevron
        // 菜单里（菜单 Content 未展开时不渲染，故这里只钉触发器；菜单项由 task-89 用例钉）。
        expect(header.find('[data-testid="sidebar-new-workspace"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="sidebar-collapse"]').exists()).toBe(true);

        // 顺序意图不变：栏头在分组列表之前（锚点必须真的存在，否则双 -1 会假绿）。
        const html = wrapper.html();
        expect(html.indexOf('data-testid="sidebar-workspace-groups"')).toBeGreaterThan(-1);
        expect(html.indexOf('data-testid="sidebar-workspaces-header"')).toBeLessThan(
            html.indexOf('data-testid="sidebar-workspace-groups"'),
        );
    });

    it("filters the session list through the shared search query", async () => {
        mockAuth();
        const store = useSessionStore();
        store.sessions = [
            {
                id: "alpha-1",
                title: "Alpha planning",
                createdAt: new Date().toISOString(),
                updatedAt: new Date().toISOString(),
            },
            {
                id: "beta-1",
                title: "Beta review",
                createdAt: new Date().toISOString(),
                updatedAt: new Date().toISOString(),
            },
        ];
        const wrapper = await mountSidebar();
        const input = wrapper.get('[data-testid="sidebar-session-search"]');
        expect(input.attributes("placeholder")).toBe("搜索会话...");

        await input.setValue("alpha");
        await flushPromises();

        expect(store.searchQuery).toBe("alpha");
        expect(wrapper.text()).toContain("Alpha planning");
        expect(wrapper.text()).not.toContain("Beta review");

        await wrapper.get('[data-testid="sidebar-search-clear"]').trigger("click");
        expect(store.searchQuery).toBe("");
        expect(wrapper.text()).toContain("Beta review");
    });

    it("shows the live width bubble only while the shell reports resizing (PLAN-0753 T3)", async () => {
        mockAuth();
        // 指针/键盘/双击三条 resize 路径整体上移到壳层（useSplitterPanelBridge 的
        // 6 条契约单测覆盖）；组件侧只剩 render-only 的显隐。
        const idle = await mountSidebar();
        expect(idle.find('[data-testid="sidebar-resize-bubble"]').exists()).toBe(false);

        const resizing = await mountSidebar({ resizing: true });
        // 文本由桥接在 @resize 里命令式写入（不进响应式宽度通道）。
        expect(resizing.get('[data-testid="sidebar-resize-bubble"]').exists()).toBe(true);
    });

    it("collapses the panel from its own header control (S2 ruling #1)", async () => {
        mockAuth();
        const wrapper = await mountSidebar();

        const collapse = wrapper.get('[data-testid="sidebar-collapse"]');
        expect(collapse.attributes("aria-expanded")).toBe("true");
        expect(collapse.attributes("aria-label")).toBe(
            `${appI18n.global.t("sidebar.collapse")} · ${appI18n.global.t("sidebar.panelLabel")}`,
        );

        await collapse.trigger("click");

        expect(wrapper.emitted("update:open")?.at(-1)).toEqual([false]);
        // The rail no longer exposes any panel/collapse toggle.
        expect(wrapper.find('[data-testid="nav-rail-panel-toggle"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="nav-rail-toggle"]').exists()).toBe(false);
    });

    it("keeps the desktop collapse action at the panel bottom on the workbench picker", async () => {
        mockAuth();
        routeState.name = "workbench-home";
        routeState.path = "/workbench";
        const wrapper = await mountSidebar();

        expect(wrapper.find('[data-testid="sidebar-session-search"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="sidebar-workspace-groups"]').exists()).toBe(true);
        const collapse = wrapper.get('[data-testid="sidebar-collapse"]');
        expect(collapse.element.parentElement?.classList.contains("mt-auto")).toBe(true);
        expect(collapse.element.parentElement?.classList.contains("shrink-0")).toBe(true);
    });

    it("labels the sessions panel collapse apart from the global rail (task-2165 / WUI-008)", async () => {
        mockAuth();
        const wrapper = await mountSidebar();
        const collapse = wrapper.get('[data-testid="sidebar-collapse"]');
        const label = collapse.attributes("aria-label");
        expect(label).toBe(
            `${appI18n.global.t("sidebar.collapse")} · ${appI18n.global.t("sidebar.panelLabel")}`,
        );
        expect(collapse.text()).toContain(appI18n.global.t("sidebar.panelLabel"));
        expect(collapse.attributes("title")).toBe(label);
    });
});
describe("Sidebar nav yield (PLAN-0582 S5-W2)", () => {
    it("renders rail-only when the shell yielded the panel, without touching the stored state", async () => {
        mockAuth();
        const wrapper = await mountSidebar({ open: true, forceCollapsed: true });
        // PLAN-0753 T3: 收起由壳层的 collapse() 驱动（panelSizeBeforeCollapseRef 记住
        // 原宽），Sidebar 不再写 aside 宽度 —— 宽度归 splitter panel。
        // 让位时改渲染折叠条，避免在 56px 内继续排版。
        expect(wrapper.find('[data-testid="sidebar-collapsed-strip"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="sidebar-panel"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="sidebar"]').attributes("style")).toBeUndefined();
        // Render-only: no state write happens on its own.
        expect(wrapper.emitted("update:open")).toBeUndefined();
    });

    it("leaves the panel rendered when forceCollapsed is false (no false positive)", async () => {
        mockAuth();
        const wrapper = await mountSidebar({ open: true, forceCollapsed: false });
        // 断点夹取（S3a audit P1-3）随几何一起上移到壳层（panel display resize）。
        expect(wrapper.get('[data-testid="sidebar"]').attributes("style")).toBeUndefined();
        expect(
            wrapper.get('[data-testid="sidebar-panel"]').attributes("aria-hidden"),
        ).toBeUndefined();
        expect(wrapper.get('[data-testid="sidebar-workspaces-header"]').exists()).toBe(true);
    });
});

/**
 * task-365 B（`D-1220` ②）：「新建工作区 / 导入源」从页内右上角搬进左栏「工作区」区头。
 * 三条判据：① 两个动作在区头可达；② 它们各自走 query 深链（页内不再持有按钮）；
 * ③ **两个 `+` 不许混语义** —— 区头 `+` = 新建工作区（无对象），分组行 `+` = 在该工作区新建会话。
 * 「如果我没做」这条会怎么红：区头不存在 ⇒ ①② 直接找不到 testid；语义混用 ⇒ ③ 的 aria-label 对不上。
 */
describe("Sidebar workspace section header (task-365 B / D-1220 ②)", () => {
    it("task-89 ① / task-1023：新建工作区一步直达，导入源在独立 chevron 菜单", async () => {
        mockAuth();
        const wrapper = await mountSidebar();
        const trigger = wrapper.get('[data-testid="sidebar-new-workspace"]');
        expect(trigger.attributes("aria-label")).toBe(zhSource.sidebar.newWorkspace);
        // task-57（SC 2.5.8 24×24 AA）判据未放宽：命中区从当时的 24.5 涨到 32（h-8 w-8 = 32px，
        // 4px 栅格同值）。
        expect(trigger.classes()).toContain("h-8");

        await trigger.trigger("click");
        await flushPromises();
        // task-1023：一次点击直接开创建弹窗，不再要求点菜单项。
        expect(wrapper.find('[data-testid="workspace-create-dialog"]').exists()).toBe(true);

        const actions = wrapper.get('[data-testid="sidebar-workspace-actions"]');
        expect(actions.attributes("aria-label")).toBe(zhSource.sidebar.moreActions);
        await actions.trigger("click");
        await flushPromises();
        expect(wrapper.get('[data-testid="sidebar-import-source"]').text()).toContain(
            zhSource.workspace.importSource,
        );
        // 区头是**列表级**动作：它出现在分组列表之前，不在任何工作区行内。
        expect(wrapper.text()).toContain(zhSource.sidebar.workspacesSection);
    });

    /**
     * task-147 / `DSD-1514`：「添加工作区」**不再**借 `?create=1` 把动作托付给路由落点。
     *
     * 旧实现 `router.push({path:'/workbench', query:{create:'1'}})` 的消费者只有选择面与工作区
     * 会话页；守卫把 `workbench-home` 重定向回工作区后，落点若是环境/设置/成员等**二级页**，
     * 那一跳没人消费 ⇒ 点上去就是「点了没反应」（真栈读数：
     * internal/A03-xihe/evidence/2026-11-21-add-workspace-entry/README.md）。现在左栏自己挂
     * 全局对话框 ⇒ **与路由无关**，且 URL 不动。
     *
     * 「如果我没做」这条会怎么红：改回 push ⇒ `pushSpy` 被调用；对话框没挂 ⇒ testid 找不到。
     */
    it("task-147: 有工作区上下文时，「添加工作区」就地开对话框、不动 URL", async () => {
        mockAuth();
        const fetchSpy = vi.spyOn(globalThis, "fetch");
        const wrapper = await mountSidebar();
        expect(wrapper.find('[data-testid="workspace-create-dialog"]').exists()).toBe(false);

        await wrapper.get('[data-testid="sidebar-new-workspace"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-create-dialog"]').exists()).toBe(true);
        expect(pushSpy).not.toHaveBeenCalled();
        fetchSpy.mockRestore();
    });

    it("task-147: 创建入口不依赖工作区上下文（无上下文时也能开对话框）", async () => {
        mockAuth("");
        const fetchSpy = vi.spyOn(globalThis, "fetch");
        const wrapper = await mountSidebar();

        await wrapper.get('[data-testid="sidebar-new-workspace"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-create-dialog"]').exists()).toBe(true);
        fetchSpy.mockRestore();
    });

    it("task-147: 导入源入口同判据 —— 就地开对话框，目标 = 当前工作区", async () => {
        mockAuth();
        const fetchSpy = vi.spyOn(globalThis, "fetch");
        const wrapper = await mountSidebar();
        expect(wrapper.find('[data-testid="workspace-import-dialog"]').exists()).toBe(false);

        await wrapper.get('[data-testid="sidebar-workspace-actions"]').trigger("click");
        await flushPromises();
        await wrapper.get('[data-testid="sidebar-import-source"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-import-dialog"]').exists()).toBe(true);
        // 目标工作区必须是**当前上下文**：选错工作区会把文件导到别处。
        expect(wrapper.findComponent(WorkspaceSourceImportDialog).props("workspaceId")).toBe(
            "ws-test",
        );
        expect(pushSpy).not.toHaveBeenCalled();
        fetchSpy.mockRestore();
    });

    it("task-147: 无工作区上下文时，导入源入口仍走「先选工作区」提示而不是开对话框", async () => {
        mockAuth("");
        const wrapper = await mountSidebar();

        await wrapper.get('[data-testid="sidebar-workspace-actions"]').trigger("click");
        await flushPromises();
        await wrapper.get('[data-testid="sidebar-import-source"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-import-dialog"]').exists()).toBe(false);
        expect(pushSpy).not.toHaveBeenCalled();
    });

    it("keeps the two plus buttons semantically distinct (header = workspace, row = session)", async () => {
        mockAuth();
        const wrapper = await mountSidebar();
        // task-89 ①：区头新增/导入现在的载体是常驻触发器（菜单里才是两个具体动作）。
        const header = wrapper.get('[data-testid="sidebar-new-workspace"]');
        expect(header.attributes("aria-label")).toBe(zhSource.sidebar.newWorkspace);
        const rowNew = wrapper
            .findAll("button")
            .filter(
                (b) =>
                    b.attributes("aria-label") ===
                    zhSource.sidebar.groupNewSessionNamed.replace("{name}", "Default Workspace"),
            );
        expect(rowNew.length).toBeGreaterThan(0);
        for (const btn of rowNew) {
            expect(btn.attributes("data-testid")).not.toBe("sidebar-new-workspace");
        }
    });

    /**
     * task-150 / `DSD-1515`：左栏「工作区设置 / 成员」第二入口已删除。
     *
     * 判据：区头只留「新建工作区菜单 + 检索 + 折叠」三件套；`sidebar-workspace-config`
     * 与它的两个菜单项**一个都不能再渲染**（设置/成员只从工作区页导航进入，属页面导航职责）。
     */
    it("task-150: header no longer renders the workspace config entry", async () => {
        mockAuth();
        const wrapper = await mountSidebar();
        expect(wrapper.find('[data-testid="sidebar-workspace-config"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="sidebar-workspace-config-settings"]').exists()).toBe(
            false,
        );
        expect(wrapper.find('[data-testid="sidebar-workspace-config-members"]').exists()).toBe(
            false,
        );
        // 区头其余动作不受影响：新建工作区触发器 + 折叠仍在。
        expect(wrapper.find('[data-testid="sidebar-new-workspace"]').exists()).toBe(true);
        // task-1399：区头的放大镜按钮已删除 —— 同一件事（搜索会话）只留搜索框一个标记，
        // 框内图标是输入框的一部分，不再在 88px 内叠第二个放大镜按钮。
        expect(wrapper.find('[data-testid="sidebar-search-action"]').exists()).toBe(false);
        // 删的是 affordance，不是功能：带 placeholder 的输入框仍在，且同态只有一个检索入口。
        expect(wrapper.findAll('[data-testid="sidebar-session-search"]')).toHaveLength(1);
        expect(wrapper.find('[data-testid="sidebar-collapse"]').exists()).toBe(true);
    });
});

/**
 * task-1432 / task-1643：左栏是「会话」面板。
 *
 * 旧的合成区头与计数已随 task-1432 退役；层级改由结构表达：
 * 面板标题 → 工作区分组 → 会话行。这里钉住新结构，避免旧 testid 回潮。
 */
describe("Sidebar sessions panel header (task-1432 / task-1643)", () => {
    function seedRow(id: string, title: string) {
        return {
            id,
            title,
            workspaceId: "ws-test",
            archived: false,
            createdAt: new Date().toISOString(),
            updatedAt: new Date().toISOString(),
        };
    }

    beforeEach(() => {
        vi.spyOn(api, "getSessions").mockResolvedValue({
            sessions: [seedRow("s-1", "Alpha planning"), seedRow("s-2", "Beta review")],
            workspace: null,
        } as unknown as Awaited<ReturnType<typeof api.getSessions>>);
        vi.spyOn(api, "getWorkspacelessSessions").mockResolvedValue({
            sessions: [seedRow("w-1", "Standalone alpha")],
            workspace: null,
        } as unknown as Awaited<ReturnType<typeof api.getWorkspacelessSessions>>);
    });

    it("uses 会话 as the panel header and keeps workspace groups", async () => {
        mockAuth();
        const wrapper = await mountSidebar();
        const header = wrapper.get('[data-testid="sidebar-workspaces-header"]');
        expect(header.text()).toContain(zhSource.sidebar.workspacesSection);
        expect(wrapper.find('[data-testid="sidebar-sessions-header"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="sidebar-sessions-count"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="sidebar-workspace-groups"]').exists()).toBe(true);
    });

    it("renders sessions from the active workspace group", async () => {
        mockAuth();
        const wrapper = await mountSidebar();
        expect(wrapper.text()).toContain("Alpha planning");
        expect(wrapper.text()).toContain("Standalone alpha");
    });

    it("rail（折叠）态不挂载面板区头，展开后出现", async () => {
        mockAuth();
        const wrapper = await mountSidebar({ open: false });
        expect(wrapper.find('[data-testid="sidebar-collapsed-strip"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="sidebar-workspaces-header"]').exists()).toBe(false);

        await wrapper.setProps({ open: true });
        await flushPromises();
        expect(wrapper.find('[data-testid="sidebar-collapsed-strip"]').exists()).toBe(false);
        expect(wrapper.findAll('[data-testid="sidebar-workspaces-header"]')).toHaveLength(1);
    });
});

/**
 * task-173 / `DSD-1464`：rail（折叠）态检索入口，形态 A（图标按钮 + reka-ui Popover）。
 *
 * <p>这里守的是三条用户可见行为：①折叠态确有检索入口且展开控件没被顶掉（e2e ⑥E2 同时断言两者）；
 * ②打开后焦点**直接**落在输入框（不是容器上再让用户 Tab）；③Esc 关闭后焦点回到触发器。
 * testid 复用 `sidebar-session-search` 是本卡口径，所以每条都顺手断言「同态只有一个」——
 * 复用 id 最怕的就是两态同时挂载出两个同名节点，让 `.get()` 与 e2e 的 count 变成掷骰子。</p>
 */
describe("Sidebar · rail 检索入口（task-173 / DSD-1464）", () => {
    it("折叠态渲染恰好一个检索入口，展开控件仍在，输入框未打开时不挂载", async () => {
        mockAuth();
        const wrapper = await mountSidebar({ open: false });

        expect(wrapper.find('[data-testid="sidebar-expand"]').exists()).toBe(true);
        expect(wrapper.findAll('[data-testid="sidebar-session-search"]')).toHaveLength(1);
        expect(wrapper.find('[data-testid="sidebar-session-search-input"]').exists()).toBe(false);
    });

    it("点检索按钮弹出 Popover：输入框获焦，且写的就是展开态那一个 searchQuery", async () => {
        mockAuth();
        const wrapper = await mountSidebar({ open: false }, { attach: true });

        await wrapper.get('[data-testid="sidebar-session-search"]').trigger("click");
        await flushPromises();

        const input = wrapper.get('[data-testid="sidebar-session-search-input"]');
        expect(document.activeElement).toBe(input.element);
        await input.setValue("alpha");
        expect(useSessionStore().searchQuery).toBe("alpha");
    });

    it("Esc 关闭 Popover 并把焦点还给触发器", async () => {
        mockAuth();
        const wrapper = await mountSidebar({ open: false }, { attach: true });

        const trigger = wrapper.get('[data-testid="sidebar-session-search"]');
        await trigger.trigger("click");
        await flushPromises();
        await wrapper.get('[data-testid="sidebar-session-search-input"]').trigger("keydown", {
            key: "Escape",
        });
        await flushPromises();

        expect(wrapper.find('[data-testid="sidebar-session-search-input"]').exists()).toBe(false);
        expect(document.activeElement).toBe(trigger.element);
    });

    it("展开态仍然只有那一个 sidebar-session-search（复用 id 不产生同态双节点）", async () => {
        mockAuth();
        const wrapper = await mountSidebar();

        expect(wrapper.find('[data-testid="sidebar-collapsed-strip"]').exists()).toBe(false);
        expect(wrapper.findAll('[data-testid="sidebar-session-search"]')).toHaveLength(1);
        expect(wrapper.find('[data-testid="sidebar-session-search-input"]').exists()).toBe(false);
    });
});
