import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import Sidebar from "../Sidebar.vue";
import { i18n as appI18n } from "../../../i18n";
import { useAuthStore } from "../../../stores/auth";
import { api } from "../../../composables/api";

/**
 * task-1870 / task-373：会话列表只属于**会话页**。
 *
 * <p>层级是 `工作台（全局 picker） > 工作区（根页/工作区页） > 会话（独立页）`：
 * 工作区根页用页内最近会话索引，工作区其它页与会话无关；工作台 picker 只选工作区。
 * 独立会话本身也是会话页，必须保留同一份入口。因此侧栏的「会话搜索 + 会话列表」必须
 * 按路由 name 条件渲染，而不是用 CSS 藏。</p>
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
        workspace: { id: "ws-test", name: "Default Workspace" },
    });
    stubWorkspaceData();
});

describe("Sidebar 会话栏只属于会话页（task-1870 / task-373）", () => {
    it("renders the session search and list on the session route", async () => {
        const wrapper = await mountSidebar("workbench-session");

        expect(wrapper.find('[data-testid="sidebar-session-search"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="sidebar-workspace-groups"]').exists()).toBe(true);
        // Work区层级的内容仍在：只摘会话面，不摘整个侧栏。
        expect(wrapper.find('[data-testid="sidebar-new-workspace"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("keeps the session search and list on a standalone chat", async () => {
        const wrapper = await mountSidebar("standalone-chat");

        expect(wrapper.find('[data-testid="sidebar-session-search"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="sidebar-workspace-groups"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="sidebar-new-workspace"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it.each([
        ["workspace root overview", "workbench-workspace"],
        ["tasks", "workspace-tasks"],
        ["decisions", "workspace-decisions"],
        ["members", "workspace-members"],
        ["resources", "workspace-resources"],
        ["automation", "workspace-scheduled-tasks"],
        ["environment", "workspace-environment"],
        ["settings", "workspace-settings"],
        ["workbench picker", "workbench-home"],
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
});
