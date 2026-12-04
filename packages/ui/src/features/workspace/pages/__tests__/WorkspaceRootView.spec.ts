import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import type * as apiModule from "../../../../composables/api";
import { i18n } from "../../../../i18n";
import { useSessionStore } from "../../../../stores/session";
import { makeWorkspace } from "../../../../tests/workspaceFixture";
import WorkbenchView from "../WorkbenchView.vue";
import WorkspaceRootView from "../WorkspaceRootView.vue";

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
const SESSION_ID = "22222222-2222-4222-8222-222222222222";

const routeState = vi.hoisted(() => ({
    params: { workspaceId: "11111111-1111-4111-8111-111111111111" } as Record<string, string>,
    query: {} as Record<string, string>,
}));
const pushedPaths = vi.hoisted(() => [] as string[]);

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
    localStorage.setItem("xihe-token", "test-token");
    localStorage.setItem("xihe-user", JSON.stringify({ id: "user-1" }));
    routeState.params = { workspaceId: WORKSPACE_ID };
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

describe("WorkspaceRootView hierarchy (task-1870)", () => {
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
});
