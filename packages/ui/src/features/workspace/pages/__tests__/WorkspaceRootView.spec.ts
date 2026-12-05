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
            archived: false,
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

        expect(wrapper.get('[data-testid="workspace-root-page"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="workspace-overview-page"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-recent-sessions"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="workspace-workbench"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-container-tabs"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-dock-toggle"]').exists()).toBe(false);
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
});
