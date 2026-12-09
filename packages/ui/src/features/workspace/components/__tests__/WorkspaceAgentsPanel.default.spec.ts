import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import type { VueWrapper } from "@vue/test-utils";
import { createPinia } from "pinia";
import { i18n } from "../../../../i18n";
import WorkspaceMembersView from "../../pages/WorkspaceMembersView.vue";

/**
 * task-116 · 方案 A UI 侧：工作区「默认智能体」。
 *
 * task-1561 后成员页与设置页分权：
 * - `WorkspaceMembersView` 只展示服务端返回的默认徽标与「尚无默认」提示；
 * - 默认 mutation 的 owner 在设置域（`/settings/**`）；task-2167 删掉了已退役的
 *   整页绑定壳与其子面板，所以本 spec 不再指向具体组件名 —— 它只钉成员页这一侧。
 *
 * 本 spec 钉成员页这一侧：徽标只认列表读面、刷新后跟随服务端；页面不再复制 set / clear 控件。
 */

/**
 * task-186：见 WorkspaceAgentsPanel.spec.ts 同款说明 —— 面板挂出的抽屉读 config store，真实 store 会拉
 * `/api/v1/provider-connections`（jsdom 里相对 URL 直接算失败）。这里只替换那条网络调用。
 */
vi.mock("../../../../services/providerConnectionService", async (importOriginal) => {
    const actual = await importOriginal<Record<string, unknown>>();
    return {
        ...actual,
        listProviderConnections: vi.fn<() => Promise<{ connections: unknown[] }>>(async () => ({
            connections: [],
        })),
    };
});

const WORKSPACE_ID = "66666666-6666-4666-8666-666666666666";
const DEFAULT_AGENT_ID = "77777777-7777-4777-8777-777777777777";
const OTHER_AGENT_ID = "88888888-8888-4888-8888-888888888888";

const routeState = vi.hoisted(() => ({
    query: {} as Record<string, string>,
}));

vi.mock("vue-router", async (importOriginal) => {
    const actual = await importOriginal<Record<string, unknown>>();
    return {
        ...actual,
        useRoute: () => ({
            name: "workspace-members",
            path: `/workbench/${WORKSPACE_ID}/members`,
            params: { workspaceId: WORKSPACE_ID },
            query: routeState.query,
        }),
        useRouter: () => ({
            push: vi.fn<() => Promise<void>>(),
            replace: vi.fn<() => Promise<void>>(),
        }),
    };
});

const apiMock = vi.hoisted(() => ({
    getWorkspaceAgents: vi.fn<() => Promise<unknown[]>>(),
    getAgentTemplates: vi.fn<() => Promise<unknown>>(),
    createAgentPrincipal: vi.fn<(input: unknown) => Promise<unknown>>(),
    updateWorkspaceAgentCap: vi.fn<() => Promise<unknown>>(),
    deleteWorkspaceAgent: vi.fn<() => Promise<void>>(),
    getWorkspaceAgentEffectiveCap: vi.fn<() => Promise<unknown>>(),
    disableAgentPrincipal: vi.fn<(principalId: string) => Promise<void>>(),
    getSelfPermissions: vi.fn<() => Promise<unknown>>(),
    getWorkspaceAgentMemories: vi.fn<() => Promise<unknown[]>>(),
    createAgentMemory: vi.fn<() => Promise<void>>(),
    updateAgentMemory: vi.fn<() => Promise<void>>(),
    deleteAgentMemory: vi.fn<() => Promise<void>>(),
    updateAgentPrincipalContextPolicy: vi.fn<() => Promise<void>>(),
    getAgentRoles: vi.fn<() => Promise<unknown[]>>(),
    getAgentSkills: vi.fn<() => Promise<unknown[]>>(),
    bindAgentRole: vi.fn<() => Promise<void>>(),
    unbindAgentRole: vi.fn<() => Promise<void>>(),
    bindAgentSkill: vi.fn<() => Promise<void>>(),
    unbindAgentSkill: vi.fn<() => Promise<void>>(),
    listPresets: vi.fn<() => Promise<unknown[]>>(),
    getSkills: vi.fn<() => Promise<unknown[]>>(),
    getWorkspaceSkills: vi.fn<(workspaceId: string) => Promise<unknown[]>>(),
    listWorkspaceAgentSpawnSessions: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    // task-959 / R38：本工作区 MCP 可见集。
    getMcpConfig: vi.fn<() => Promise<unknown>>(),
    request: vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>(),
    listWorkspaceMembers: vi.fn<() => Promise<unknown[]>>(),
    // task-116：默认智能体写面（CP 端点尚未落地）。
    setWorkspaceAgentDefault: vi.fn<(workspaceId: string, principalId: string) => Promise<void>>(),
    clearWorkspaceAgentDefault:
        vi.fn<(workspaceId: string, principalId: string) => Promise<void>>(),
}));

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = (await importOriginal()) as Record<string, unknown>;
    return {
        ...actual,
        api: apiMock,
        request: apiMock.request,
        ApiError: class MockApiError extends Error {
            problem: { code: string; detail?: string; status?: number };
            constructor(
                code: string,
                detail = "CREATE_ACCOUNT permission is required",
                status?: number,
            ) {
                super(detail);
                this.name = "MockApiError";
                this.problem = { code, detail, status };
            }
        },
    };
});

vi.mock("../../../../stores/auth", async (importOriginal) => {
    const actual = await importOriginal<Record<string, unknown>>();
    return {
        ...actual,
        useAuthStore: () => ({
            isAdmin: true,
            canReadInstanceContent: true,
            canManageWorkspacePolicy: true,
            canManageWorkspace: true,
            canViewMembers: true,
            workspace: { id: WORKSPACE_ID, name: "Workspace", workspaceRole: "OWNER" },
            user: { id: "99999999-9999-4999-8999-999999999999" },
            ensureSelfPermissions: vi.fn<() => Promise<void>>(async () => undefined),
        }),
    };
});

const WORKSPACE_MANAGE = {
    userId: "99999999-9999-4999-8999-999999999999",
    instanceCapabilities: [],
    instancePermissions: [],
    workspaces: [
        {
            workspaceId: WORKSPACE_ID,
            workspaceAdmin: true,
            permissions: [{ actionClass: "MANAGE_WORKSPACE_AGENTS", resource: WORKSPACE_ID }],
        },
    ],
};

/** 只有读权限：能看见默认标记，但不能改（fail-closed，不让人点了才发现没权限）。 */
const READ_ONLY = {
    userId: "99999999-9999-4999-8999-999999999999",
    instanceCapabilities: [],
    instancePermissions: [{ actionClass: "READ", resource: "*" }],
    workspaces: [],
};

function agent(id: string, name: string, isDefault = false) {
    return {
        principalId: id,
        name,
        templateId: null,
        templateName: null,
        createdAt: new Date().toISOString(),
        permissionsSnapshot: [],
        bound: true,
        disabled: false,
        ...(isDefault ? { isDefault: true } : {}),
    };
}

const mountedWrappers: VueWrapper[] = [];

function mountPanel() {
    const wrapper = mount(WorkspaceMembersView, {
        attachTo: document.body,
        global: {
            plugins: [i18n, createPinia()],
            stubs: { RouterLink: { props: ["to"], template: '<a :href="to"><slot /></a>' } },
        },
    }) as VueWrapper;
    mountedWrappers.push(wrapper);
    return wrapper;
}

async function mountLoaded() {
    const wrapper = mountPanel();
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    routeState.query = {};
    localStorage.removeItem("xihe-pending-agent-principals");
    for (const fn of Object.values(apiMock)) fn.mockReset();
    apiMock.getWorkspaceAgents.mockResolvedValue([]);
    apiMock.request.mockResolvedValue({ agents: [], bindableCandidates: [] });
    apiMock.listWorkspaceMembers.mockResolvedValue([]);
    apiMock.getMcpConfig.mockResolvedValue({ mcpServers: {} });
    apiMock.getAgentTemplates.mockResolvedValue({
        layer: "instance",
        workspaceId: null,
        templates: [],
    });
    apiMock.getWorkspaceAgentMemories.mockResolvedValue([]);
    apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_MANAGE);
    apiMock.getAgentRoles.mockResolvedValue([]);
    apiMock.getAgentSkills.mockResolvedValue([]);
    apiMock.listPresets.mockResolvedValue([]);
    apiMock.getSkills.mockResolvedValue([]);
    apiMock.getWorkspaceSkills.mockResolvedValue([]);
    apiMock.setWorkspaceAgentDefault.mockResolvedValue(undefined);
    apiMock.clearWorkspaceAgentDefault.mockResolvedValue(undefined);
});

afterEach(() => {
    for (const wrapper of mountedWrappers.splice(0)) wrapper.unmount();
    vi.clearAllMocks();
    document.body.innerHTML = "";
});

describe("WorkspaceAgentsPanel · 默认智能体（task-116 方案 A）", () => {
    it("marks only the server-declared default row and leaves mutation to the bindings owner", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([
            agent(DEFAULT_AGENT_ID, "Default agent", true),
            agent(OTHER_AGENT_ID, "Other agent"),
        ]);
        const wrapper = await mountLoaded();

        expect(
            wrapper
                .find(`[data-testid="workspace-agent-default-badge-${DEFAULT_AGENT_ID}"]`)
                .exists(),
        ).toBe(true);
        expect(
            wrapper
                .find(`[data-testid="workspace-agent-default-badge-${OTHER_AGENT_ID}"]`)
                .exists(),
        ).toBe(false);
        // task-1561：成员表只读展示；默认开关 owner 在设置域（task-2167 后不再指名已删面板）。
        expect(wrapper.find('[data-testid^="workspace-agent-default-set-"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid^="workspace-agent-default-clear-"]').exists()).toBe(
            false,
        );
    });

    it("moves the badge only after the shared panel re-reads the server list", async () => {
        apiMock.getWorkspaceAgents
            .mockResolvedValueOnce([
                agent(DEFAULT_AGENT_ID, "Default agent", true),
                agent(OTHER_AGENT_ID, "Other agent"),
            ])
            .mockResolvedValueOnce([
                agent(DEFAULT_AGENT_ID, "Default agent"),
                agent(OTHER_AGENT_ID, "Other agent", true),
            ]);
        const wrapper = await mountLoaded();
        expect(
            wrapper
                .find(`[data-testid="workspace-agent-default-badge-${DEFAULT_AGENT_ID}"]`)
                .exists(),
        ).toBe(true);
        await wrapper.get('[data-testid="workspace-agent-refresh"]').trigger("click");
        await flushPromises();

        // 标记来自重新读取的列表，不是成员页本地缓存。
        expect(apiMock.getWorkspaceAgents).toHaveBeenCalledTimes(2);
        expect(
            wrapper
                .find(`[data-testid="workspace-agent-default-badge-${OTHER_AGENT_ID}"]`)
                .exists(),
        ).toBe(true);
        expect(
            wrapper
                .find(`[data-testid="workspace-agent-default-badge-${DEFAULT_AGENT_ID}"]`)
                .exists(),
        ).toBe(false);
    });

    it("does not expose clear-default on the members table", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([
            agent(DEFAULT_AGENT_ID, "Default agent", true),
        ]);
        const wrapper = await mountLoaded();

        expect(
            wrapper
                .find(`[data-testid="workspace-agent-default-badge-${DEFAULT_AGENT_ID}"]`)
                .exists(),
        ).toBe(true);
        expect(
            wrapper
                .find(`[data-testid="workspace-agent-default-clear-${DEFAULT_AGENT_ID}"]`)
                .exists(),
        ).toBe(false);
        expect(apiMock.clearWorkspaceAgentDefault).not.toHaveBeenCalled();
        expect(apiMock.setWorkspaceAgentDefault).not.toHaveBeenCalled();
    });

    it("no longer turns a missing mutation endpoint into a members-row error surface", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([
            agent(DEFAULT_AGENT_ID, "Default agent", true),
            agent(OTHER_AGENT_ID, "Other agent"),
        ]);
        const wrapper = await mountLoaded();

        expect(wrapper.find('[data-testid="workspace-agent-default-error"]').exists()).toBe(false);
        expect(apiMock.setWorkspaceAgentDefault).not.toHaveBeenCalled();
    });

    it("keeps the badge visible and offers no mutation without MANAGE_WORKSPACE_AGENTS", async () => {
        apiMock.getSelfPermissions.mockResolvedValue(READ_ONLY);
        apiMock.getWorkspaceAgents.mockResolvedValue([
            agent(DEFAULT_AGENT_ID, "Default agent", true),
            agent(OTHER_AGENT_ID, "Other agent"),
        ]);
        const wrapper = await mountLoaded();

        expect(
            wrapper
                .find(`[data-testid="workspace-agent-default-badge-${DEFAULT_AGENT_ID}"]`)
                .exists(),
        ).toBe(true);
        expect(wrapper.find('[data-testid^="workspace-agent-default-set-"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid^="workspace-agent-default-clear-"]').exists()).toBe(
            false,
        );
        expect(wrapper.find('[data-testid^="workspace-agent-default-disabled-"]').exists()).toBe(
            false,
        );
        expect(apiMock.setWorkspaceAgentDefault).not.toHaveBeenCalled();
    });

    it("explains what the default does and warns when the workspace has none", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([agent(OTHER_AGENT_ID, "Other agent")]);
        const wrapper = await mountLoaded();

        const hint = wrapper.get('[data-testid="workspace-agent-default-hint"]');
        expect(hint.text()).toContain(i18n.global.t("workspaceAgents.noDefaultHint"));
    });
});
