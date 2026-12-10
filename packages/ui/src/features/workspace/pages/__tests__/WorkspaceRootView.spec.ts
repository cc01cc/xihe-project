import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import type * as apiModule from "../../../../composables/api";
import { i18n } from "../../../../i18n";
import { useSessionStore } from "../../../../stores/session";
import { useAuthStore } from "../../../../stores/auth";
import { ApiError } from "../../../../composables/api";
import { makeWorkspace } from "../../../../tests/workspaceFixture";
import WorkbenchView from "../WorkbenchView.vue";
import WorkspaceRootView from "../WorkspaceRootView.vue";

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const SESSION_ID = "22222222-2222-4222-8222-222222222222";
const previousDocumentTitle = document.title;

const routeState = vi.hoisted(() => ({
    name: "workbench-workspace" as string,
    params: { workspaceId: "11111111-1111-4111-8111-111111111111" } as Record<string, string>,
    query: {} as Record<string, string>,
}));
const pushedPaths = vi.hoisted(() => [] as string[]);
const pushTargets = vi.hoisted(() => [] as Array<string | { name?: string; params?: unknown }>);

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn<(...args: unknown[]) => unknown>(),
        replace: vi.fn<(...args: unknown[]) => unknown>(),
        beforeEach: vi.fn<(...args: unknown[]) => unknown>(),
        afterEach: vi.fn<(...args: unknown[]) => unknown>(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    RouterLink: { template: "<a><slot /></a>" },
    useRoute: () => routeState,
    useRouter: () => ({
        push: (target: string) => {
            pushedPaths.push(target);
            pushTargets.push(target);
        },
        replace: vi.fn<(...args: unknown[]) => unknown>(),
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
        ],
    }),
    onBeforeRouteLeave: () => undefined,
    onBeforeRouteUpdate: () => undefined,
}));

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getWorkspace: vi.fn<typeof actual.api.getWorkspace>(),
            getSessions: vi.fn<typeof actual.api.getSessions>(),
            getWorkspaceEnvironment: vi.fn<typeof actual.api.getWorkspaceEnvironment>(),
            listWorkspaceMembers: vi.fn<typeof actual.api.listWorkspaceMembers>(),
            getWorkspaceAgents: vi.fn<typeof actual.api.getWorkspaceAgents>(),
            getSelfPermissions: vi.fn<typeof actual.api.getSelfPermissions>(),
        },
    };
});

const apiMock = vi.mocked((await import("../../../../composables/api")).api, true);

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    sessionStorage.clear();
    vi.clearAllMocks();
    pushedPaths.length = 0;
    pushTargets.length = 0;
    localStorage.setItem("xihe-token", "test-token");
    localStorage.setItem("xihe-user", JSON.stringify({ id: "user-1" }));
    routeState.params = { workspaceId: WORKSPACE_ID };
    routeState.name = "workbench-workspace";
    routeState.query = {};

    apiMock.getWorkspace.mockResolvedValue(
        makeWorkspace({
            id: WORKSPACE_ID,
            name: "Root workspace",
            workspaceRole: "OWNER",
        }) as never,
    );
    apiMock.getSessions.mockResolvedValue({
        sessions: [
            {
                id: SESSION_ID,
                title: "Recent session",
                createdAt: "2026-12-01T00:00:00Z",
                updatedAt: "2026-12-03T00:00:00Z",
                workspaceId: WORKSPACE_ID,
                archived: false,
                agentPrincipalId: null,
            },
        ],
    } as never);
    apiMock.getWorkspaceEnvironment.mockResolvedValue({
        workspaceId: WORKSPACE_ID,
        status: "ready",
        executionMode: "windows-host",
    } as never);
    apiMock.listWorkspaceMembers.mockResolvedValue([]);
    apiMock.getWorkspaceAgents.mockResolvedValue([]);
    apiMock.getSelfPermissions.mockResolvedValue({
        userId: "user-1",
        instanceCapabilities: [],
        instancePermissions: [],
        workspaces: [
            {
                workspaceId: WORKSPACE_ID,
                workspaceAdmin: true,
                permissions: [{ actionClass: "MANAGE_WORKSPACE_AGENTS", resource: WORKSPACE_ID }],
            },
        ],
    } as never);

    useSessionStore().sessions = [
        {
            id: SESSION_ID,
            title: "Recent session",
            createdAt: "2026-12-01T00:00:00Z",
            updatedAt: "2026-12-03T00:00:00Z",
            workspaceId: WORKSPACE_ID,
        },
    ];
});

afterEach(() => {
    document.title = previousDocumentTitle;
});

describe("WorkspaceRootView hierarchy (task-1870)", () => {
    it("sets the real WorkbenchView route title from the workspace and restores it on unmount", async () => {
        const wrapper = mount(WorkbenchView, { global: { plugins: [i18n] } });
        await flushPromises();

        expect(document.title).toBe("Root workspace · 羲和");
        wrapper.unmount();
        expect(document.title).toBe(previousDocumentTitle);
    });

    it("keeps exactly one h1 on the workspace root overview", async () => {
        const wrapper = mount(WorkspaceRootView, { global: { plugins: [i18n] } });
        await flushPromises();

        expect(wrapper.findAll("h1")).toHaveLength(1);
        expect(wrapper.get('[data-testid="workspace-overview-title"]').text()).toBe(
            "Root workspace",
        );
        wrapper.unmount();
    });

    it("uses the no-workspace empty state as the page's single h1", () => {
        const auth = useAuthStore();
        auth.workspace = null;
        routeState.params = {};

        const wrapper = mount(WorkspaceRootView, { global: { plugins: [i18n] } });
        expect(wrapper.findAll("h1")).toHaveLength(1);
        expect(wrapper.get('[data-testid="workspace-root-title"]').text()).toBe(
            i18n.global.t("workspace.noWorkspaceTitle", {}, { locale: "zh-Hans" }),
        );
        expect(document.title).toBe("暂无工作区 · 羲和");
        wrapper.unmount();
    });

    it("renders the workspace overview and no workbench container chrome", async () => {
        const wrapper = mount(WorkbenchView, { global: { plugins: [i18n] } });
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-root-page"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-overview-page"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-recent-sessions"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-workbench"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-container-tabs"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-dock-toggle"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("摘要首帧不把未返回的计数画成「—」（task-2165 / WUI-011）", async () => {
        let releaseMembers!: (value: never[]) => void;
        let releaseAgents!: (value: never[]) => void;
        apiMock.listWorkspaceMembers.mockReturnValue(
            new Promise<never[]>((resolve) => {
                releaseMembers = resolve;
            }) as never,
        );
        apiMock.getWorkspaceAgents.mockReturnValue(
            new Promise<never[]>((resolve) => {
                releaseAgents = resolve;
            }) as never,
        );
        const wrapper = mount(WorkspaceRootView, { global: { plugins: [i18n] } });
        await flushPromises();

        // 请求仍在飞：两个计数都应是「读取中…」，而不是「—」这种「没有」的语义。
        expect(wrapper.get('[data-testid="workspace-overview-human-count"]').text()).toBe(
            i18n.global.t("workspace.overviewLoadingCount", {}, { locale: "zh-Hans" }),
        );
        expect(wrapper.get('[data-testid="workspace-overview-agent-count"]').text()).toBe(
            i18n.global.t("workspace.overviewLoadingCount", {}, { locale: "zh-Hans" }),
        );
        expect(wrapper.get('[data-testid="workspace-overview-guard-count"]').text()).toBe(
            i18n.global.t("workspace.overviewLoadingCount", {}, { locale: "zh-Hans" }),
        );

        // 返回后读数落定；0 是真实读数，也不能退回「—」。
        releaseMembers([]);
        releaseAgents([]);
        await flushPromises();
        expect(wrapper.get('[data-testid="workspace-overview-human-count"]').text()).toBe("0");
        expect(wrapper.get('[data-testid="workspace-overview-agent-count"]').text()).toBe("0");
        expect(wrapper.get('[data-testid="workspace-overview-guard-count"]').text()).toBe("0");
        wrapper.unmount();
    });

    it("按来源区分已启用且已绑定的智能体和系统守卫", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([
            ...Array.from({ length: 3 }, () => ({ origin: "USER", bound: true, disabled: false })),
            ...Array.from({ length: 4 }, () => ({
                origin: "SYSTEM_PRESET",
                bound: true,
                disabled: false,
            })),
            { origin: "USER", bound: false, disabled: false },
            { origin: "SYSTEM_PRESET", bound: true, disabled: true },
        ] as never);
        const wrapper = mount(WorkspaceRootView, { global: { plugins: [i18n] } });
        await flushPromises();
        expect(wrapper.get('[data-testid="workspace-overview-agent-count"]').text()).toBe("3");
        expect(wrapper.get('[data-testid="workspace-overview-guard-count"]').text()).toBe("4");
        wrapper.unmount();
    });

    it("opens the recent-session index entry as a session route", async () => {
        const wrapper = mount(WorkspaceRootView, { global: { plugins: [i18n] } });
        await flushPromises();

        await wrapper.get(`[data-testid="recent-sessions-item-${SESSION_ID}"]`).trigger("click");
        expect(pushedPaths).toEqual([`/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`]);
        wrapper.unmount();
    });

    it("caps the recent-session index at the workspace-root limit", async () => {
        const sessions = Array.from({ length: 12 }, (_, index) => ({
            id: `22222222-2222-4222-8222-${String(index).padStart(12, "0")}`,
            title: `Recent session ${index + 1}`,
            createdAt: "2026-12-01T00:00:00Z",
            updatedAt: `2026-12-${String(index + 1).padStart(2, "0")}T00:00:00Z`,
            workspaceId: WORKSPACE_ID,
            archived: false,
        }));
        apiMock.getSessions.mockResolvedValue({ sessions } as never);
        useSessionStore().sessions = sessions as never;

        const wrapper = mount(WorkspaceRootView, { global: { plugins: [i18n] } });
        await flushPromises();

        expect(wrapper.findAll('[data-testid^="recent-sessions-item-"]')).toHaveLength(8);
        wrapper.unmount();
    });

    it("权限分流：成员看到联系管理员指引，管理员看到实例模型配置入口", async () => {
        apiMock.getSelfPermissions.mockResolvedValue({
            userId: "user-1",
            instanceCapabilities: [],
            instancePermissions: [],
            workspaces: [
                {
                    workspaceId: WORKSPACE_ID,
                    workspaceAdmin: true,
                    permissions: [
                        { actionClass: "WRITE_WORKSPACE_CONTENT", resource: "*" },
                        {
                            actionClass: "MANAGE_WORKSPACE_AGENTS",
                            resource: "*",
                        },
                    ],
                },
            ],
        } as never);
        apiMock.getWorkspaceAgents.mockResolvedValue([
            {
                principalId: "agent-default",
                name: "Lead",
                templateId: null,
                templateName: null,
                createdAt: "2026-12-01T00:00:00Z",
                origin: "USER",
                permissionsSnapshot: [],
                bound: true,
                disabled: false,
                isDefault: true,
            },
        ]);
        const sessionApi = (await import("../../../../stores/session")).useSessionStore();
        const createSpy = vi.spyOn(sessionApi, "createSession").mockRejectedValue(
            new ApiError({
                status: 400,
                code: "PROVIDER_CONNECTION_AMBIGUOUS",
                detail: "Multiple usable chat connections (2)",
                requestId: "req-root-provider",
            }),
        );
        const auth = useAuthStore();
        const wrapper = mount(WorkspaceRootView, { global: { plugins: [i18n] } });
        await flushPromises();

        await wrapper.get('[data-testid="workspace-overview-open-sessions"]').trigger("click");
        await flushPromises();

        const member = wrapper.get('[data-testid="workspace-agent-provider-member-guidance"]');
        expect(member.text()).toContain(
            i18n.global.t("workspace.providerNoticeMemberHint", {}, { locale: "zh-Hans" }),
        );
        // task-1939 P1-02：notice 必须在概览头部的主动作区内，而不是排在整页概览之后。
        // 修前 1440×900 跑到 y=888（越过 900 视口），鼠标点击后首屏没有任何可见反馈。
        const notice = wrapper.get('[data-testid="workspace-agent-session-notice"]');
        const primaryNoticeRegion = wrapper.get(
            '[data-testid="workspace-overview-primary-notice"]',
        );
        expect(
            primaryNoticeRegion.find('[data-testid="workspace-agent-session-notice"]').exists(),
        ).toBe(true);
        // DOM 顺序：notice 必须先于概览摘要（首屏动作点附近），不能落在最近会话之后。
        expect(
            notice.element.compareDocumentPosition(
                wrapper.get('[data-testid="workspace-overview-summaries"]').element,
            ) & Node.DOCUMENT_POSITION_FOLLOWING,
        ).toBe(Node.DOCUMENT_POSITION_FOLLOWING);
        expect(
            wrapper.get('[data-testid="workspace-agent-provider-open-my-settings"]').text(),
        ).toBe(i18n.global.t("workspace.openMyModelSettings", {}, { locale: "zh-Hans" }));
        expect(wrapper.get('[data-testid="workspace-agent-provider-request-admin"]').text()).toBe(
            i18n.global.t("workspace.requestProviderAdminAction", {}, { locale: "zh-Hans" }),
        );
        expect(wrapper.get('[data-testid="workspace-agent-provider-view-access"]').text()).toBe(
            i18n.global.t("workspace.providerNoticeViewRole", {}, { locale: "zh-Hans" }),
        );
        expect(wrapper.find('[data-testid="workspace-agent-provider-settings"]').exists()).toBe(
            false,
        );
        await wrapper
            .get('[data-testid="workspace-agent-provider-open-my-settings"]')
            .trigger("click");
        await wrapper.get('[data-testid="workspace-agent-provider-view-access"]').trigger("click");
        expect(pushedPaths).toContain("/settings/user/model-config");
        expect(pushedPaths).toContain("/settings/authorization-overview");

        auth.user = {
            id: "user-1",
            email: "admin@xihe.local",
            capabilities: {
                isInstanceAdmin: true,
                isInstanceSuper: false,
                workspaceAdminOf: [WORKSPACE_ID],
            },
        } as never;
        await flushPromises();

        const admin = wrapper.get('[data-testid="workspace-agent-provider-settings"]');
        expect(admin.text()).toBe(
            i18n.global.t("workspace.openProviderSettings", {}, { locale: "zh-Hans" }),
        );
        await admin.trigger("click");
        expect(pushedPaths).toContain("/settings/instance/model-config");

        createSpy.mockRestore();
        wrapper.unmount();
    });

    it("Viewer 的新建会话恢复落到概览，不把成员管理当成可执行入口", async () => {
        localStorage.setItem(
            "xihe-workspace",
            JSON.stringify({
                id: WORKSPACE_ID,
                name: "Read-only workspace",
                workspaceRole: "VIEWER",
                canWrite: false,
            }),
        );
        apiMock.getWorkspace.mockResolvedValue(
            makeWorkspace({
                id: WORKSPACE_ID,
                name: "Read-only workspace",
                workspaceRole: "VIEWER",
                canWrite: false,
            }) as never,
        );
        const wrapper = mount(WorkspaceRootView, { global: { plugins: [i18n] } });
        await flushPromises();

        // Viewer 的首屏 CTA 应由 CP 的写权限判定关闭；这里仍驱动同一入口，
        // 验证即使收到恢复态，落点也不是不可操作的成员编辑器。
        await wrapper.get('[data-testid="workspace-overview-open-sessions"]').trigger("click");
        await flushPromises();

        const hint = wrapper.get('[data-testid="workspace-agent-unavailable-hint"]');
        expect(hint.text()).toContain(
            i18n.global.t("workspace.viewerSessionRecovery", {}, { locale: "zh-Hans" }),
        );
        const action = wrapper.get('[data-testid="workspace-agent-unavailable-manage"]');
        expect(action.attributes("disabled")).toBeUndefined();
        expect(action.text()).toBe(
            i18n.global.t("workspace.returnToWorkspaceOverview", {}, { locale: "zh-Hans" }),
        );
    });

    it("零 Agent 且无 MANAGE_WORKSPACE_AGENTS：给概览返回路径而不是成员页", async () => {
        apiMock.getSelfPermissions.mockResolvedValue({
            userId: "user-1",
            instanceCapabilities: [],
            instancePermissions: [],
            workspaces: [
                {
                    workspaceId: WORKSPACE_ID,
                    workspaceAdmin: false,
                    permissions: [],
                },
            ],
        } as never);
        const wrapper = mount(WorkspaceRootView, { global: { plugins: [i18n] } });
        await flushPromises();

        await wrapper.get('[data-testid="workspace-overview-open-sessions"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="workspace-agent-unavailable-hint"]').exists()).toBe(
            true,
        );
        expect(wrapper.get('[data-testid="workspace-agent-unavailable-manage"]').text()).toBe(
            i18n.global.t("workspace.returnToWorkspaceOverview", {}, { locale: "zh-Hans" }),
        );
    });

    /**
     * task-1939 P1-02：provider-required 失败必须与「新建会话」动作同屏。
     * jsdom 不求值 Tailwind，不能量真实像素；这里钉**区域归属**（notice 在概览头部动作区，
     * 且先于摘要/最近会话），真实 1440/390 视口由 e2e 几何用例补。
     */
    it("provider-required 通知挂在新建会话动作区，先于概览摘要与最近会话", async () => {
        // 与「权限分流」用例同一失败路径：默认 Agent 缺失时点入口先走选择器；
        // 本用例要验的是 provider 失败后的通知位置，所以直接驱动选择器的创建动作。
        apiMock.getSelfPermissions.mockResolvedValue({
            userId: "user-1",
            instanceCapabilities: [],
            instancePermissions: [],
            workspaces: [
                {
                    workspaceId: WORKSPACE_ID,
                    workspaceAdmin: true,
                    permissions: [
                        { actionClass: "WRITE_WORKSPACE_CONTENT", resource: "*" },
                        { actionClass: "MANAGE_WORKSPACE_AGENTS", resource: "*" },
                    ],
                },
            ],
        } as never);
        apiMock.getWorkspaceAgents.mockResolvedValue([
            {
                principalId: "agent-default",
                name: "Lead",
                templateId: null,
                templateName: null,
                createdAt: "2026-12-01T00:00:00Z",
                origin: "USER",
                permissionsSnapshot: [],
                bound: true,
                disabled: false,
                isDefault: true,
            },
        ]);
        const sessionStore = useSessionStore();
        const createSpy = vi.spyOn(sessionStore, "createSession").mockRejectedValue(
            new ApiError({
                status: 400,
                code: "PROVIDER_REQUIRED",
                detail: "No provider binding",
                requestId: "req-provider-required",
            }),
        );

        const wrapper = mount(WorkspaceRootView, { global: { plugins: [i18n] } });
        await flushPromises();
        // 直接驱动「默认 Agent」的直接创建路径：列表已声明默认，单点入口就会提交，
        // 不经过选择器的空态（空态是另一条已有用例）。这里是同一失败路径的真实 UI 调用。
        await wrapper.get('[data-testid="workspace-overview-open-sessions"]').trigger("click");
        await flushPromises();

        // 反证门槛：没有 notice 时区域仍挂载（slot 本身在），所以先钉通知真的产生，
        // 再钉它落在动作区。修前失败的形态是「notice 只存在于页面最底部」。
        expect(wrapper.find('[data-testid="workspace-agent-session-notice"]').exists()).toBe(true);
        const region = wrapper.get('[data-testid="workspace-overview-primary-notice"]');
        expect(region.find('[data-testid="workspace-agent-session-notice"]').exists()).toBe(true);
        const notice = region.get('[data-testid="workspace-agent-session-notice"]');
        expect(notice.text()).toContain(
            i18n.global.t("workspace.providerNoticeMissingConnection", {}, { locale: "zh-Hans" }),
        );
        expect(
            notice.element.compareDocumentPosition(
                wrapper.get('[data-testid="workspace-overview-recent-sessions"]').element,
            ) & Node.DOCUMENT_POSITION_FOLLOWING,
        ).toBe(Node.DOCUMENT_POSITION_FOLLOWING);

        createSpy.mockRestore();
        wrapper.unmount();
    });
});
