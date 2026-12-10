import { beforeEach, describe, expect, it, vi } from "vitest";
import { nextTick } from "vue";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import Sidebar from "../Sidebar.vue";
import { i18n as appI18n } from "../../../i18n";
import { useAuthStore } from "../../../stores/auth";
import { api } from "../../../composables/api";

/**
 * task-2225：侧栏会话栏常驻于工作台 picker、工作区概览与具体会话页。
 *
 * <p>进入会话、返回概览或切换工作区时，搜索与工作区分组保持同一份入口；任务、决策、
 * 成员、资源、自动化、环境与设置页仍不常驻会话栏。组件必须按路由 name 条件渲染，
 * 而不是用 CSS 藏。</p>
 */
const { pushSpy, routeState } = vi.hoisted(() => ({
    pushSpy: vi.fn<() => Promise<void>>(),
    routeState: {
        name: "workbench-session" as string,
        params: { workspaceId: "ws-test" } as Record<string, string>,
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
    RouterLink: { template: "<a><slot /></a>" },
    useRouter: () => ({ push: pushSpy }),
    useRoute: () => routeState,
}));

const i18n = createI18n({
    legacy: false,
    locale: "zh-Hans",
    fallbackLocale: "zh-Hans",
    messages: { "zh-Hans": appI18n.global.getLocaleMessage("zh-Hans") },
});

function stubWorkspaceData() {
    vi.spyOn(api, "listWorkspaces").mockResolvedValue([
        { id: "ws-test", name: "Default Workspace" },
    ] as never);
    vi.spyOn(api, "getSessions").mockResolvedValue({
        sessions: [],
        workspace: null,
    } as never);
    vi.spyOn(api, "getWorkspacelessSessions").mockResolvedValue({
        sessions: [],
        workspace: null,
    } as never);
}

async function mountSidebar(routeName: string) {
    routeState.name = routeName;
    const wrapper = mount(Sidebar, {
        props: { open: true, width: 280, isMobile: false },
        global: {
            plugins: [i18n],
            stubs: { Teleport: { template: "<div><slot /></div>" } },
        },
    });
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    sessionStorage.clear();
    pushSpy.mockClear();
    vi.restoreAllMocks();
    const auth = useAuthStore();
    auth.$patch({
        token: "mock-token",
        user: { id: "u-1", email: "tester@xihe.local" },
        workspace: {
            id: "ws-test",
            name: "Default workspace",
            workspaceRole: "OWNER",
            hostPath: String.raw`C:\Users\tester\.xihe\workspaces\default`,
        },
    });
    stubWorkspaceData();
});

function stubTwoWorkspaces() {
    vi.spyOn(api, "listWorkspaces").mockResolvedValue([
        {
            id: "ws-test",
            name: "Default workspace",
            workspaceRole: "OWNER",
            hostPath: String.raw`C:\Users\tester\.xihe\workspaces\default`,
        },
        { id: "ws-next", name: "Next Workspace" },
    ] as never);
}

function sessionRow(id: string, title: string) {
    return {
        id,
        title,
        workspaceId: "ws-test",
        createdAt: "2026-12-10T00:00:00Z",
        updatedAt: "2026-12-10T00:00:00Z",
        kind: null,
        spawnedFromSessionId: null,
        agentPrincipalId: null,
    };
}

describe("Sidebar 会话栏常驻工作台入口、概览与会话页（task-2225）", () => {
    it.each([
        ["workspace overview", "workbench-workspace"],
        ["workbench picker", "workbench-home"],
        ["session", "workbench-session"],
        ["standalone chat", "standalone-chat"],
    ])("renders the session search and list on %s", async (_label, routeName) => {
        const wrapper = await mountSidebar(routeName);

        expect(wrapper.find('[data-testid="sidebar-session-search"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="sidebar-workspace-groups"]').exists()).toBe(true);
        // 工作区层级的内容仍在：只摘会话面，不摘整个侧栏。
        expect(wrapper.find('[data-testid="sidebar-new-workspace"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it.each([
        ["tasks", "workspace-tasks"],
        ["decisions", "workspace-decisions"],
        ["members", "workspace-members"],
        ["resources", "workspace-resources"],
        ["automation", "workspace-scheduled-tasks"],
        ["environment", "workspace-environment"],
        ["settings", "workspace-settings"],
    ])(
        "hides only the session column on %s and keeps workspace groups",
        async (_label, routeName) => {
            const wrapper = await mountSidebar(routeName);

            expect(wrapper.find('[data-testid="sidebar-session-search"]').exists()).toBe(false);
            expect(wrapper.find('[data-testid="sidebar-workspace-groups"]').exists()).toBe(true);
            expect(wrapper.find('[data-testid="sidebar-workspace-group-ws-test"]').exists()).toBe(
                true,
            );
            expect(
                wrapper.find('[data-testid="sidebar-workspace-group-body-ws-test"]').exists(),
            ).toBe(false);
            expect(wrapper.find('[data-testid="sidebar-new-workspace"]').exists()).toBe(true);
            wrapper.unmount();
        },
    );

    it("keeps the list mounted and follows the active workspace after switching", async () => {
        stubTwoWorkspaces();
        const wrapper = await mountSidebar("workbench-workspace");
        const auth = useAuthStore();

        expect(wrapper.find('[data-testid="sidebar-session-search"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="sidebar-workspace-group-body-ws-test"]').exists()).toBe(
            true,
        );

        auth.$patch({ workspace: { id: "ws-next", name: "Next Workspace" } });
        await nextTick();
        await flushPromises();

        expect(wrapper.find('[data-testid="sidebar-session-search"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="sidebar-workspace-group-body-ws-next"]').exists()).toBe(
            true,
        );
        wrapper.unmount();
    });

    it("summarizes seeded default sessions without making the host path resident", async () => {
        stubTwoWorkspaces();
        vi.mocked(api.getSessions).mockResolvedValue({
            sessions: [sessionRow("s-1", "First"), sessionRow("s-2", "Second")],
            workspace: null,
        } as never);
        const wrapper = await mountSidebar("workbench-session");

        expect(wrapper.find('[data-testid="sidebar-workspace-group-ws-test"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="sidebar-workspace-group-ws-next"]').exists()).toBe(true);
        const summary = wrapper.get('[data-testid="sidebar-workspace-summary-ws-test"]');
        expect(summary.text()).toContain("共 2 个参与的会话");
        expect(summary.text()).toContain(i18n.global.t("workspaceNav.environment"));
        expect(wrapper.text()).not.toContain(String.raw`C:\Users\tester\.xihe\workspaces\default`);
        await summary.trigger("click");
        expect(pushSpy).toHaveBeenCalledWith("/workbench/ws-test/environment");
        expect(wrapper.text()).not.toContain("Default workspace");
        wrapper.unmount();
    });

    it("keeps the current default workspace summary available after list failure", async () => {
        useAuthStore().$patch({
            workspace: {
                id: "ws-test",
                name: "Default workspace",
                workspaceRole: "VIEWER",
                hostPath: null,
            },
        });
        vi.spyOn(api, "listWorkspaces").mockRejectedValue(
            new Error("403 workspace list unavailable"),
        );
        const wrapper = await mountSidebar("workbench-session");

        expect(wrapper.find('[data-testid="sidebar-groups-warning"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="sidebar-workspace-group-ws-test"]').exists()).toBe(true);
        const summary = wrapper.get('[data-testid="sidebar-workspace-summary-ws-test"]');
        expect(summary.text()).toContain("共 0 个参与的会话");
        expect(summary.text()).toContain(i18n.global.t("workspaceNav.environment"));
        expect(wrapper.text()).not.toContain("%USERPROFILE%");
        expect(wrapper.find('[data-testid="sidebar-groups-warning-retry"]').exists()).toBe(true);
        wrapper.unmount();
    });
});
