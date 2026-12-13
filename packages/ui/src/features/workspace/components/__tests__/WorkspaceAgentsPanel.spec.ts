import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import type { VueWrapper } from "@vue/test-utils";
import { createPinia } from "pinia";
import { i18n } from "../../../../i18n";
import { ApiError } from "../../../../composables/api";
import WorkspaceMembersView from "../../pages/WorkspaceMembersView.vue";

const WORKSPACE_ID = "66666666-6666-4666-8666-666666666666";

const routeState = vi.hoisted(() => ({
    workspaceId: "66666666-6666-4666-8666-666666666666",
    query: {} as Record<string, string>,
}));

vi.mock("vue-router", async (importOriginal) => {
    const actual = await importOriginal<Record<string, unknown>>();
    return {
        ...actual,
        useRoute: () => ({
            name: "workspace-members",
            path: `/workbench/${routeState.workspaceId}/members`,
            params: { workspaceId: routeState.workspaceId },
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
    // 可绑定候选读面走通用 `request`（`api.ts` 无该方法，也不在本写域）。
    request: vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>(),
    getAgentTemplates: vi.fn<() => Promise<unknown>>(),
    // 创建改为对象入参（name/templateId/scope/defaultModel*/allowedModels）。
    createAgentPrincipal: vi.fn<(input: unknown) => Promise<unknown>>(),
    updateWorkspaceAgentCap: vi.fn<() => Promise<unknown>>(),
    deleteWorkspaceAgent: vi.fn<() => Promise<void>>(),
    // live 生效权限读面（详情/编辑区打开时读一次）。
    getWorkspaceAgentEffectiveCap: vi.fn<() => Promise<unknown>>(),
    disableAgentPrincipal: vi.fn<(principalId: string) => Promise<void>>(),
    // 权威能力投影（CP `GET /me/permissions`）。
    getSelfPermissions: vi.fn<() => Promise<unknown>>(),
    // 只读记忆列表。
    getWorkspaceAgentMemories: vi.fn<() => Promise<unknown[]>>(),
    // 记忆写入面（无 type、归档软删、启用开关走 contextPolicy）。
    createAgentMemory: vi.fn<() => Promise<void>>(),
    updateAgentMemory: vi.fn<() => Promise<void>>(),
    deleteAgentMemory: vi.fn<() => Promise<void>>(),
    updateAgentPrincipalContextPolicy: vi.fn<() => Promise<void>>(),
    // 角色 / 技能区块（六条 agent 子资源 + 两条候选清单）。
    getAgentRoles: vi.fn<() => Promise<unknown[]>>(),
    getAgentSkills: vi.fn<() => Promise<unknown[]>>(),
    bindAgentRole: vi.fn<() => Promise<void>>(),
    unbindAgentRole: vi.fn<() => Promise<void>>(),
    bindAgentSkill: vi.fn<() => Promise<void>>(),
    unbindAgentSkill: vi.fn<() => Promise<void>>(),
    listPresets: vi.fn<() => Promise<unknown[]>>(),
    getSkills: vi.fn<() => Promise<unknown[]>>(),
    getWorkspaceSkills: vi.fn<(workspaceId: string) => Promise<unknown[]>>(),
    // workspace 级「委派的子会话」权威读面（只读、按主体展开时拉取）。
    listWorkspaceAgentSpawnSessions: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
    // 本工作区 MCP 可见集（成员可读；默认空）。
    getMcpEffective: vi.fn<() => Promise<unknown>>(),
    // 所有 Agent 主体共用同一主体写门；origin 只表示普通成员或系统预置。
    updateAgentPrincipal: vi.fn<(principalId: string, body: unknown) => Promise<unknown>>(),
    // 成员页壳：人类行与智能体行共用同一张 DataTable。
    listWorkspaceMembers: vi.fn<() => Promise<unknown[]>>(),
    // 记忆披露条读主体治理元数据。
    getAgentPrincipal: vi.fn<(principalId: string) => Promise<unknown>>(),
}));

const configMock = vi.hoisted(() => ({
    fetchDomain: vi.fn<(domain: string) => Promise<Record<string, string>>>(),
    putLayerConfig: vi.fn<() => Promise<void>>(),
}));

vi.mock("../../../../stores/config", async (importOriginal) => {
    const actual = await importOriginal<Record<string, unknown>>();
    return {
        ...actual,
        useConfigStore: () => configMock,
    };
});

/**
 * 面板挂出 AgentPrincipalDetailDrawer，它的 setup 读 `useConfigStore()`（抽屉 :120）
 * ⇒ 真实的 config store 会在 jsdom 里拉 `/api/v1/provider-connections`；相对 URL 在 Node fetch 下直接
 * ERR_INVALID_URL，变成 unhandled rejection 把同文件其余用例一起拖红。抽屉自己的 spec 是整块 mock
 * store，这里只把那条网络调用换成空列表 —— 补的是装配（缺 pinia 后新暴露的副作用），不改被测定行为。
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

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = (await importOriginal()) as Record<string, unknown>;
    return {
        ...actual,
        api: apiMock,
        request: apiMock.request,
        // 真实 ApiError 收 ProblemDetails 对象；替身照抄这个形状，
        // 面板只读 problem.code / problem.status。
        ApiError: class MockApiError extends Error {
            problem: { code: string; detail?: string; status?: number; requestId?: string };
            constructor(problem: {
                code: string;
                detail?: string;
                status?: number;
                requestId?: string;
            }) {
                super(problem.detail ?? problem.code ?? "CREATE_ACCOUNT permission is required");
                this.name = "MockApiError";
                this.problem = problem;
            }
        },
    };
});

const admin = { value: true };
/**
 * 面板的鉴权面是三件（能力位 / `READ_INSTANCE_CONTENT` 原子 / `MANAGE_WORKSPACE_POLICY` 原子）。
 * 本 spec 不测判据轴，只测面板行为 ⇒ 三个都绑同一个 `admin` 开关，保持既有用例语义不变；
 * 判据轴本身由 authStore 单测与 18 处对照表（evidence/2026-11-13-a1-isadmin-cp-guard-matrix）负责。
 */
vi.mock("../../../../stores/auth", async (importOriginal) => {
    const actual = await importOriginal<Record<string, unknown>>();
    return {
        ...actual,
        useAuthStore: () => ({
            isAdmin: admin.value,
            canReadInstanceContent: admin.value,
            canManageWorkspacePolicy: admin.value,
            canManageWorkspace: true,
            canViewMembers: true,
            workspace: { id: WORKSPACE_ID, name: "Workspace", workspaceRole: "OWNER" },
            user: { id: "99999999-9999-4999-8999-999999999999" },
            ensureSelfPermissions: vi.fn<() => Promise<void>>(async () => undefined),
        }),
    };
});

/**
 * 面板没有 `open` 开关 —— 挂载即打开（dock 标签激活 / 移动端弹窗），
 * 加载时机是 `onMounted`。测试照这个生命周期挂载，不再用 `setProps({ open: true })`。
 */
async function mountOpenedPanel() {
    const wrapper = mountTracked({
        attachTo: document.body,
        global: {
            plugins: [i18n, createPinia()],
            stubs: { RouterLink: { props: ["to"], template: '<a :href="to"><slot /></a>' } },
        },
    });
    await flushPromises();
    // 智能体行由 WorkspaceMembersView 的 DataTable 渲染，行内工作区维度
    // （cap / memory / delegated / roles / skills）只在行展开后存在。旧 spec 的观测起点
    // 是"挂载即可见"，这里统一展开到同一层；各用例仍只断言自己的域。
    const expanders = wrapper.findAll(
        'button[data-testid^="workspace-agent-expand-"][aria-expanded="false"]',
    );
    for (const expander of expanders) {
        await expander.trigger("click");
    }
    await flushPromises();
    return wrapper;
}

function mainRow(wrapper: VueWrapper, principalId: string) {
    return wrapper.get(`[data-testid="workspace-agent-${principalId}"]`);
}

/**
 * 快照原子从「首屏平铺」改成「摘要 + 折叠」，折叠态由 reka `CollapsibleContent`
 * 卸载节点。断言要分别证明「折叠态看不到单条原子」与「展开后逐条可见」两面。
 */

beforeEach(() => {
    admin.value = true;
    routeState.workspaceId = WORKSPACE_ID;
    routeState.query = {};
    localStorage.removeItem("xihe-pending-agent-principals");
    // `clearAllMocks` 只清调用记录，**不清 `mockResolvedValueOnce`/`mockRejectedValueOnce`
    // 的未消费队列**；一旦上一条用例留下的 once 值排到本用例，行为就随顺序变化
    // （`toHaveBeenCalledTimes(2)` 因此红）。这里用 `mockReset` 把队列一并清空，再重设默认值。
    // `getWorkspaceAgents` 也有 `mockResolvedValueOnce`（L445 等）——未消费的 once 队列会
    // 优先于 `mockResolvedValue` 生效，让本用例拿到"另一个智能体"（例如 `memory.enabled=false`），
    // 于是「新建记忆」按钮 `:disabled` 为 true、点击无效、`v-if` 永不渲染。
    apiMock.getWorkspaceAgents.mockReset();
    apiMock.request.mockReset();
    apiMock.request.mockImplementation(async (path) =>
        path.includes("/governance")
            ? { ownerUserId: "88888888-8888-4888-8888-888888888888" }
            : { agents: [], bindableCandidates: [] },
    );
    apiMock.getWorkspaceAgentMemories.mockReset();
    apiMock.createAgentMemory.mockReset();
    apiMock.deleteAgentMemory.mockReset();
    apiMock.listWorkspaceAgentSpawnSessions.mockReset();
    apiMock.getWorkspaceAgents.mockResolvedValue([]);
    apiMock.listWorkspaceMembers.mockReset();
    apiMock.listWorkspaceMembers.mockResolvedValue([]);
    apiMock.getAgentPrincipal.mockReset();
    apiMock.getAgentPrincipal.mockResolvedValue({
        principalId: "77777777-7777-4777-8777-777777777777",
        dataPartition: "principal",
        contentVisibilityPolicy: "owner_metadata_only",
    });
    apiMock.getAgentSkills.mockReset();
    apiMock.getAgentSkills.mockResolvedValue([]);
    apiMock.getSkills.mockReset();
    apiMock.getSkills.mockResolvedValue([]);
    apiMock.getWorkspaceSkills.mockReset();
    apiMock.getWorkspaceSkills.mockResolvedValue([]);
    apiMock.listPresets.mockResolvedValue([]);
    apiMock.getMcpEffective.mockReset();
    apiMock.getMcpEffective.mockResolvedValue({ servers: [], count: 0 });
    apiMock.getAgentTemplates.mockResolvedValue({
        layer: "instance",
        workspaceId: null,
        templates: [],
    });
    apiMock.updateWorkspaceAgentCap.mockResolvedValue({});
    apiMock.deleteWorkspaceAgent.mockResolvedValue(undefined);
    apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
    apiMock.getWorkspaceAgentMemories.mockResolvedValue([]);
    apiMock.updateAgentPrincipal.mockReset();
    apiMock.updateAgentPrincipal.mockResolvedValue({
        principalId: "77777777-7777-4777-8777-777777777777",
        hooks: null,
        contextPolicy: null,
        delegationPolicy: null,
    });
    apiMock.getAgentRoles.mockReset();
    apiMock.getAgentRoles.mockResolvedValue([]);
    configMock.fetchDomain.mockReset();
    configMock.fetchDomain.mockResolvedValue({ memoryInjectionOptOut: "false" });
    configMock.putLayerConfig.mockReset();
    configMock.putLayerConfig.mockResolvedValue(undefined);
    // 默认给一个合法 live 视图（各用例按需覆盖）；reset 清掉未消费的 once 队列。
    apiMock.getWorkspaceAgentEffectiveCap.mockReset();
    apiMock.getWorkspaceAgentEffectiveCap.mockResolvedValue({
        principalId: "77777777-7777-4777-8777-777777777777",
        workspaceId: WORKSPACE_ID,
        effectiveCap: [],
        capSource: { binding: "role-binding" },
        provenance: { principalGrantIds: [], bindingGrantIds: [], grantSources: {} },
        defaultGrants: { readFace: ["workspace-member"] },
        bound: false,
    });
});

afterEach(() => {
    // teleport 到 body 的 Dialog 必须 unmount 才会重置 open 状态；清 innerHTML 不够
    // （`document.body.innerHTML = ""` 只删 DOM 节点，Vue 的 `open` 仍是 true ⇒ 下一条用例
    //  挂载时"上一个对话框还开着"，`wrapper.get(...)` 会取到别的对话框里的元素）。
    for (const wrapper of mountedWrappers.splice(0)) wrapper.unmount();
    vi.clearAllMocks();
    document.body.innerHTML = "";
});

/** 所有挂载都登记，`afterEach` 统一 `unmount()`（teleport 组件的 open 状态只能靠卸载重置）。 */
const mountedWrappers: VueWrapper[] = [];

function mountTracked(options: Parameters<typeof mount>[1]): VueWrapper {
    const wrapper = mount(WorkspaceMembersView, options) as VueWrapper;
    mountedWrappers.push(wrapper);
    return wrapper;
}
// ── agent 三档 scope / 模型意图 / disable / 来源徽标 ────────────
// PERSONAL-only fixture 不再持有 CREATE_OWN_AGENT；改用仍存在的 user 层原子
// MEMORY_WRITE_SELF——三个用例的语义都是「不持 MANAGE_WORKSPACE_AGENTS ⇒ fail-closed」。
const WORKSPACE_ONLY = {
    userId: "99999999-9999-4999-8999-999999999999",
    instanceCapabilities: [],
    instancePermissions: [],
    workspaces: [
        {
            workspaceId: WORKSPACE_ID,
            workspaceAdmin: true,
            // 显式上限的"操作者越权"预判比较的是**操作者自己持有的动作原子**，
            // 所以能改 write 上限的人必然自己持有 `write`；夹具按真实形态补齐，而不是
            // 只留管理原子（否则每条显式保存都会被本地预判挡下）。
            permissions: [
                { actionClass: "MANAGE_WORKSPACE_AGENTS", resource: WORKSPACE_ID },
                { actionClass: "read", resource: "*" },
                { actionClass: "write", resource: "*" },
                { actionClass: "exec", resource: "*" },
            ],
        },
    ],
};
// ── 作用域写面退出（UI 不再提供 scope 选择）────────────────────────

describe("WorkspaceAgentsPanel scope write exit", () => {
    it("does not render a scope write control", async () => {
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        const wrapper = await mountOpenedPanel();
        expect(wrapper.find('[data-testid="agent-principal-scope"]').exists()).toBe(false);
        expect(wrapper.html()).not.toContain("data-agent-scope");
    });
});

describe("WorkspaceAgentsPanel list rows", () => {
    const boundAgent = {
        principalId: "77777777-7777-4777-8777-777777777777",
        name: "helper",
        templateId: null,
        templateName: "Starter",
        createdAt: "2026-11-02T00:00:00Z",
        permissionsSnapshot: [],
        bound: true,
        disabled: false,
        defaultModelProvider: "openai",
        defaultModelName: "gpt-4o-mini",
        allowedModels: [{ provider: "openai", model: "gpt-4o-mini" }],
    };

    it("renders the merged-table row without a retired tier/scope/model control", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([boundAgent]);
        const wrapper = await mountOpenedPanel();
        const row = mainRow(wrapper, boundAgent.principalId);
        expect(row.text()).toContain(boundAgent.name);
        expect(row.text()).toContain(boundAgent.templateName);
        expect(
            wrapper
                .find('[data-testid="agent-scope-badge-77777777-7777-4777-8777-777777777777"]')
                .exists(),
        ).toBe(false);
        expect(
            wrapper
                .find('[data-testid="agent-default-model-77777777-7777-4777-8777-777777777777"]')
                .exists(),
        ).toBe(false);
        expect(wrapper.html()).not.toContain("data-agent-scope");
    });

    it("keeps subject disable read-only on the members table", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([{ ...boundAgent, disabled: true }]);
        const wrapper = await mountOpenedPanel();
        expect(
            wrapper
                .find('[data-testid="agent-disabled-badge-77777777-7777-4777-8777-777777777777"]')
                .exists(),
        ).toBe(true);
        expect(
            wrapper
                .find(
                    '[data-testid="workspace-agent-disable-77777777-7777-4777-8777-777777777777"]',
                )
                .exists(),
        ).toBe(false);
        expect(
            wrapper
                .find('[data-testid="agent-skills-edit-link-77777777-7777-4777-8777-777777777777"]')
                .text(),
        ).toBe(i18n.global.t("workspace.agentCandidatesCreateLink"));
        expect(apiMock.disableAgentPrincipal).not.toHaveBeenCalled();
        expect(apiMock.updateAgentPrincipal).not.toHaveBeenCalled();
    });
});

// 主体级绑定 / 停用动作已收口到组织成员详情；本页仅保留
// 「候选主体 → 绑定到本工作区」这一条工作区写路径。原 row-level bind 用例不再是现行合同。
describe("WorkspaceAgentsPanel row-level subject mutations retired", () => {
    it("does not render a duplicate bind or disable control on a table row", async () => {
        const agent = {
            principalId: "bbbbbbbb-3333-4333-8333-bbbbbbbbbbbb",
            name: "Unbound personal",
            templateId: null,
            templateName: null,
            createdAt: "2026-11-02T00:00:00Z",
            permissionsSnapshot: [],
            bound: false,
            disabled: false,
        };
        apiMock.getWorkspaceAgents.mockResolvedValue([agent]);
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        const wrapper = await mountOpenedPanel();
        const row = mainRow(wrapper, agent.principalId);

        expect(row.find(`[data-testid="agent-bind-row-${agent.principalId}"]`).exists()).toBe(
            false,
        );
        expect(
            row.find(`[data-testid="workspace-agent-disable-${agent.principalId}"]`).exists(),
        ).toBe(false);
        expect(
            row.find(`[data-testid="workspace-agent-unbind-${agent.principalId}"]`).exists(),
        ).toBe(false);
        expect(
            wrapper.find('[data-testid="agent-unbound-badge-' + agent.principalId + '"]').exists(),
        ).toBe(true);
    });
});

// ── 面板**只绑不建**。候选来自 `?includeBindable=true`。────────────
describe("WorkspaceAgentsPanel bindable candidates", () => {
    const CANDIDATE = {
        principalId: "dddddddd-4444-4444-8444-dddddddddddd",
        name: "候选主体",
        origin: "USER",
        disabled: false,
        isDefault: false,
        bindable: true,
        unbindableReason: null,
    };

    function candidatesEnvelope(
        bindableCandidates: unknown[],
        agents: unknown[] = [],
    ): { agents: unknown[]; bindableCandidates: unknown[] } {
        return { agents, bindableCandidates };
    }

    function mockCandidateRequest(candidates: unknown[], agents: unknown[] = []): void {
        apiMock.request.mockImplementation(async (path) =>
            path.includes("/governance")
                ? { ownerUserId: "88888888-8888-4888-8888-888888888888" }
                : candidatesEnvelope(candidates, agents),
        );
    }

    it("reads the flagged read face and offers a bind for each candidate", async () => {
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        mockCandidateRequest([CANDIDATE]);
        const wrapper = await mountOpenedPanel();

        expect(apiMock.request).toHaveBeenCalledWith(
            `/workspaces/${WORKSPACE_ID}/agents?includeBindable=true`,
        );
        const row = wrapper.get(`[data-testid="agent-candidate-${CANDIDATE.principalId}"]`);
        expect(row.text()).toContain(CANDIDATE.name);
        // origin 只表示来源；普通成员显示「用户创建」。
        expect(
            row.get(`[data-testid="agent-candidate-origin-${CANDIDATE.principalId}"]`).text(),
        ).toContain(i18n.global.t("agentPrincipalDetail.originUser"));
        const bind = row.get(`[data-testid="agent-candidate-bind-${CANDIDATE.principalId}"]`);
        expect(bind.attributes("disabled")).toBeUndefined();
        wrapper.unmount();
    });

    it("drops candidates without a valid origin instead of defaulting them to USER", async () => {
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        mockCandidateRequest([
            {
                ...CANDIDATE,
                principalId: "ffffffff-6666-4666-8666-ffffffffffff",
                name: "缺来源",
                origin: undefined,
            },
            CANDIDATE,
        ]);
        const wrapper = await mountOpenedPanel();

        expect(
            wrapper
                .find('[data-testid="agent-candidate-ffffffff-6666-4666-8666-ffffffffffff"]')
                .exists(),
        ).toBe(false);
        expect(
            wrapper.find(`[data-testid="agent-candidate-${CANDIDATE.principalId}"]`).exists(),
        ).toBe(true);
        wrapper.unmount();
    });

    it("binds a candidate through the idempotent baseline PUT and refreshes both reads", async () => {
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        mockCandidateRequest([CANDIDATE]);
        apiMock.updateWorkspaceAgentCap.mockResolvedValue({});
        const wrapper = await mountOpenedPanel();

        await wrapper
            .get(`[data-testid="agent-candidate-bind-${CANDIDATE.principalId}"]`)
            .trigger("click");
        await flushPromises();

        // 绑定 = 省略 permissions（CP 记 capSource=baseline），不是显式 `[]`。
        expect(apiMock.updateWorkspaceAgentCap).toHaveBeenCalledWith(
            WORKSPACE_ID,
            CANDIDATE.principalId,
            undefined,
        );
        // 绑定后列表与候选都重读：已绑定的主体不得继续留在候选里。
        expect(apiMock.getWorkspaceAgents).toHaveBeenCalledTimes(2);
        expect(apiMock.request).toHaveBeenCalledTimes(2);
        wrapper.unmount();
    });

    it("never lists an already-bound principal as a candidate", async () => {
        const boundRow = { ...CANDIDATE, principalId: "eeeeeeee-5555-4555-8555-eeeeeeeeeeee" };
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        apiMock.getWorkspaceAgents.mockResolvedValue([
            {
                principalId: boundRow.principalId,
                name: "已绑定",
                templateId: null,
                templateName: null,
                createdAt: "2026-11-24T00:00:00Z",
                permissionsSnapshot: [],
                bound: true,
                disabled: false,
            },
        ]);
        mockCandidateRequest([boundRow, CANDIDATE]);
        const wrapper = await mountOpenedPanel();

        expect(
            wrapper.find(`[data-testid="agent-candidate-${boundRow.principalId}"]`).exists(),
            "已绑定行不得重复出现在候选里",
        ).toBe(false);
        expect(
            wrapper.find(`[data-testid="agent-candidate-${CANDIDATE.principalId}"]`).exists(),
        ).toBe(true);
        wrapper.unmount();
    });

    it("keeps a disabled candidate unselectable and states the reason", async () => {
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        mockCandidateRequest([
            {
                ...CANDIDATE,
                disabled: true,
                bindable: false,
                unbindableReason: "AGENT_PRINCIPAL_DISABLED",
            },
        ]);
        const wrapper = await mountOpenedPanel();

        const bind = wrapper.get(`[data-testid="agent-candidate-bind-${CANDIDATE.principalId}"]`);
        expect(bind.attributes("disabled")).toBeDefined();
        expect(
            wrapper
                .get(`[data-testid="agent-candidate-unbindable-${CANDIDATE.principalId}"]`)
                .text(),
        ).toContain(i18n.global.t("workspace.agentCandidateDisabled"));
        wrapper.unmount();
    });

    it("tells a 403 apart from an empty candidate list", async () => {
        const forbidden = new ApiError({
            status: 403,
            code: "FORBIDDEN",
            detail: "forbidden",
            requestId: "req-forbidden",
        });
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        apiMock.request.mockRejectedValue(forbidden);
        const wrapper = await mountOpenedPanel();

        const copy = wrapper.get('[data-testid="agent-candidates-forbidden"]');
        expect(copy.text()).toContain(i18n.global.t("workspace.agentCandidatesForbidden"));
        expect(copy.text()).toContain("（FORBIDDEN）");
        expect(wrapper.find('[data-testid="agent-candidates-empty"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("shows an explicit empty state (not a dead end) when nothing is bindable", async () => {
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        mockCandidateRequest([]);
        const wrapper = await mountOpenedPanel();

        expect(wrapper.get('[data-testid="agent-candidates-empty"]').text()).toContain(
            i18n.global.t("workspace.agentCandidatesEmpty"),
        );
        expect(wrapper.find('[data-testid="agent-candidates-forbidden"]').exists()).toBe(false);
        wrapper.unmount();
    });
});

// ── UI 差距收口：cap 编辑入口与错误呈现 ─────────────────────────────────────
