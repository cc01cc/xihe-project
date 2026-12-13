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
        ApiError: class MockApiError extends Error {
            problem: { code: string; detail?: string; status?: number; requestId?: string };
            constructor(
                problem: { code: string; detail?: string; status?: number } | string,
                detail = "CREATE_ACCOUNT permission is required",
                status?: number,
            ) {
                super(typeof problem === "string" ? detail : (problem.detail ?? problem.code));
                this.name = "MockApiError";
                this.problem =
                    typeof problem === "string" ? { code: problem, detail, status } : problem;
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

describe("WorkspaceAgentsPanel read-only memory", () => {
    const PRINCIPAL_ID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
    const agentWithMemory = {
        principalId: PRINCIPAL_ID,
        name: "memo agent",
        templateId: null,
        templateName: null,
        createdAt: "2026-11-02T00:00:00Z",
        permissionsSnapshot: [],
        bound: true,
        disabled: false,
    };
    const toggle = `[data-testid="agent-memory-toggle-${PRINCIPAL_ID}"]`;

    it("lists the rows the server returned (pinned / updatedAt / content; no type badge)", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([agentWithMemory]);
        apiMock.getWorkspaceAgentMemories.mockResolvedValue([
            {
                id: "memory-1",
                pinned: true,
                updatedAt: "2026-11-02T10:00:00Z",
                content: "偏好中文回答",
            },
            {
                id: "memory-2",
                pinned: false,
                updatedAt: "2026-11-02T11:00:00Z",
                content: "项目使用 Vue 3",
            },
        ]);
        const wrapper = await mountOpenedPanel();

        await wrapper.get(toggle).trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-memory-partitions"]').exists()).toBe(true);
        expect(
            wrapper
                .get('[data-testid="agent-memory-partition-agent_private"]')
                .attributes("aria-selected"),
        ).toBe("true");
        expect(
            wrapper
                .get('[data-testid="agent-memory-partition-other_users"]')
                .attributes("disabled"),
        ).toBeDefined();
        expect(apiMock.getWorkspaceAgentMemories).toHaveBeenCalledWith(PRINCIPAL_ID, WORKSPACE_ID);
        const items = wrapper.findAll('[data-testid^="agent-memory-item-"]');
        expect(items).toHaveLength(2);
        // 用户裁定 v2：CP 删 type 列 ⇒ UI 不再有 profile/fact 徽标。
        expect(wrapper.find('[data-testid^="agent-memory-type-"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="agent-memory-pinned-memory-1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="agent-memory-pinned-memory-2"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="agent-memory-updated-memory-1"]').text()).toContain(
            "更新于",
        );
        expect(wrapper.get('[data-testid="agent-memory-content-memory-2"]').text()).toContain(
            "项目使用 Vue 3",
        );
        // 只读语义必须在 UI 上说清，否则会被当成"存不进去的 bug"。
        expect(wrapper.get('[data-testid="agent-memory-readonly-hint"]').text()).toContain(
            "记忆写入在后续版本开放",
        );
        // 只读：记忆区内没有任何写入/编辑控件，只有一个重试按钮的容身处也不该出现。
        const panel = wrapper.get(`[data-testid="agent-memory-panel-${PRINCIPAL_ID}"]`);
        expect(panel.find("input, textarea, select").exists()).toBe(false);
        expect(panel.find('[data-testid^="agent-memory-retry-"]').exists()).toBe(false);
    });

    it("shows the explicit empty-state copy instead of a blank area", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([agentWithMemory]);
        apiMock.getWorkspaceAgentMemories.mockResolvedValue([]);
        const wrapper = await mountOpenedPanel();

        await wrapper.get(toggle).trigger("click");
        await flushPromises();

        expect(wrapper.get('[data-testid="agent-memory-empty"]').text()).toBe(
            "该主体暂无记忆（记忆写入需记忆写入权限授权）",
        );
        expect(wrapper.find('[data-testid="agent-memory-list"]').exists()).toBe(false);
    });

    it("shows the loading state while the request is in flight", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([agentWithMemory]);
        let finishLoading!: (rows: unknown[]) => void;
        apiMock.getWorkspaceAgentMemories.mockReturnValue(
            new Promise((done) => {
                finishLoading = done;
            }),
        );
        const wrapper = await mountOpenedPanel();

        await wrapper.get(toggle).trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-memory-loading"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="agent-memory-empty"]').exists()).toBe(false);

        finishLoading([]);
        await flushPromises();
        expect(wrapper.find('[data-testid="agent-memory-loading"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="agent-memory-empty"]').exists()).toBe(true);
    });

    it("treats 404 as 'no permission or not found' and offers a retry", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([agentWithMemory]);
        apiMock.getWorkspaceAgentMemories.mockRejectedValueOnce(
            new ApiError({
                status: 404,
                code: "AGENT_PRINCIPAL_NOT_FOUND",
                requestId: "test-request",
            }),
        );
        const wrapper = await mountOpenedPanel();

        await wrapper.get(toggle).trigger("click");
        await flushPromises();

        const failed = wrapper.get('[data-testid="agent-memory-failed"]');
        expect(failed.text()).toContain("无权限查看该主体的记忆，或该主体不存在");
        expect(wrapper.find('[role="alert"]').text()).toContain("无权限");

        // 重试走同一路径，成功后回到列表态（失败不是死路）。
        apiMock.getWorkspaceAgentMemories.mockResolvedValueOnce([
            {
                id: "memory-3",
                type: "fact",
                pinned: false,
                updatedAt: "2026-11-02T12:00:00Z",
                content: "retry worked",
            },
        ]);
        await wrapper.get(`[data-testid="agent-memory-retry-${PRINCIPAL_ID}"]`).trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-memory-failed"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="agent-memory-item-memory-3"]').exists()).toBe(true);
    });

    it("closes the panel on the second click and drops stale rows", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([agentWithMemory]);
        apiMock.getWorkspaceAgentMemories.mockResolvedValue([
            {
                id: "memory-1",
                type: "profile",
                pinned: false,
                updatedAt: "2026-11-02T10:00:00Z",
                content: "x",
            },
        ]);
        const wrapper = await mountOpenedPanel();

        await wrapper.get(toggle).trigger("click");
        await flushPromises();
        expect(wrapper.get(toggle).attributes("aria-expanded")).toBe("true");

        await wrapper.get(toggle).trigger("click");
        await flushPromises();

        expect(wrapper.get(toggle).attributes("aria-expanded")).toBe("false");
        expect(wrapper.find(`[data-testid="agent-memory-panel-${PRINCIPAL_ID}"]`).exists()).toBe(
            false,
        );
        expect(wrapper.find('[data-testid^="agent-memory-item-"]').exists()).toBe(false);
    });
});

// ── 生命周期 + 单一宿主（dock 标签 / 移动端弹窗） ────────────────────────
describe("WorkspaceAgentsPanel lifecycle", () => {
    it("loads the list and the capability projection once per mount", async () => {
        // 迁移后没有 `open` prop：挂载即打开，加载必须在 onMounted 发生（否则标签打开后是空壳）。
        await mountOpenedPanel();

        expect(apiMock.getWorkspaceAgents).toHaveBeenCalledTimes(1);
        expect(apiMock.getSelfPermissions).toHaveBeenCalledTimes(1);
    });
});

// ── 记忆写入面（v2 裁定）──────────────────────────────────────────
describe("WorkspaceAgentsPanel memory write surface", () => {
    const PRINCIPAL_ID = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";
    const MEMORY_WRITE_GRANTED = {
        userId: "99999999-9999-4999-8999-999999999999",
        instanceCapabilities: [],
        instancePermissions: [],
        workspaces: [
            {
                workspaceId: WORKSPACE_ID,
                workspaceAdmin: false,
                permissions: [{ actionClass: "MEMORY_WRITE", resource: WORKSPACE_ID }],
            },
        ],
    };
    const agentWithWritableMemory = {
        principalId: PRINCIPAL_ID,
        name: "writable agent",
        templateId: null,
        templateName: null,
        createdAt: "2026-11-02T00:00:00Z",
        permissionsSnapshot: [],
        bound: true,
        disabled: false,
        // 「启用记忆」开关必须与现值合并且不丢其它 key。
        // `enabled` 必须**显式 true** —— 契约缺省是 false，本组用例测的是"记忆开着时的
        // 写入面"（新建记忆按钮 `:disabled="!memoryEnabled"`），靠"缺省=开"的老口径会变成
        // 用一个错误的默认值撑起五条用例。
        contextPolicy: { window: 5, memory: { policyVersion: 1, enabled: true } },
    };
    const toggle = `[data-testid="agent-memory-toggle-${PRINCIPAL_ID}"]`;

    async function mountWithMemory() {
        apiMock.getSelfPermissions.mockResolvedValue(MEMORY_WRITE_GRANTED);
        // 给每次挂载**独立的深拷贝**。组件在「启用记忆」开关里会就地改
        // `agent.contextPolicy`（`toggleMemoryEnabled` 里 `agent.contextPolicy = merged`），
        // 若直接把模块级 fixture 交给 mock，上一条用例把 `memory.enabled` 改成 `false` 后会
        // 永久污染后续用例 ⇒ 「新建记忆」按钮 `:disabled`、点击无效、表单永不渲染。
        apiMock.getWorkspaceAgents.mockResolvedValue([structuredClone(agentWithWritableMemory)]);
        apiMock.getWorkspaceAgentMemories.mockResolvedValue([
            {
                id: "memory-1",
                pinned: false,
                updatedAt: "2026-11-03T10:00:00Z",
                content: "偏好中文回答",
                origin: "manual",
            },
            {
                id: "memory-2",
                pinned: true,
                updatedAt: "2026-11-03T11:00:00Z",
                content: "项目使用 Vue 3",
            },
        ]);
        const wrapper = await mountOpenedPanel();
        await wrapper.get(toggle).trigger("click");
        await flushPromises();
        expect(wrapper.find("[data-testid='agent-memory-partitions']").exists()).toBe(true);
        return wrapper;
    }

    it("creates a memory without a type field and re-reads the list", async () => {
        const wrapper = await mountWithMemory();
        apiMock.createAgentMemory.mockResolvedValue(undefined);

        await wrapper
            .get(`[data-testid="agent-memory-create-open-${PRINCIPAL_ID}"]`)
            .trigger("click");
        // 对话框是 `v-if`，点击后还需一次 flush 才挂载；若靠"上一条用例已经等过"才碰巧可用，
        // 顺序一变就取不到元素。改为本用例自己等它出现。
        await flushPromises();
        await wrapper
            .get(`[data-testid="agent-memory-create-content-${PRINCIPAL_ID}"]`)
            .setValue("本仓库使用 pnpm");
        await wrapper
            .get(`[data-testid="agent-memory-create-save-${PRINCIPAL_ID}"]`)
            .trigger("click");
        await flushPromises();

        expect(apiMock.createAgentMemory).toHaveBeenCalledWith(PRINCIPAL_ID, WORKSPACE_ID, {
            content: "本仓库使用 pnpm",
            pinned: false,
        });
        expect(apiMock.getWorkspaceAgentMemories).toHaveBeenCalledTimes(2);
    });

    it("archives through the confirmation and re-reads the list", async () => {
        const wrapper = await mountWithMemory();
        apiMock.deleteAgentMemory.mockResolvedValue(undefined);

        await wrapper.get('[data-testid="agent-memory-archive-memory-1"]').trigger("click");
        // 确认卡片是条件渲染，点开后需 flush 再断言；不依赖兄弟用例留下的渲染时机。
        await flushPromises();
        expect(
            wrapper.get('[data-testid="agent-memory-archive-confirm-memory-1"]').text(),
        ).toContain("显示已归档");
        await wrapper
            .get('[data-testid="agent-memory-archive-confirm-button-memory-1"]')
            .trigger("click");
        await flushPromises();

        expect(apiMock.deleteAgentMemory).toHaveBeenCalledWith(
            PRINCIPAL_ID,
            WORKSPACE_ID,
            "memory-1",
        );
        expect(apiMock.getWorkspaceAgentMemories).toHaveBeenCalledTimes(2);
    });

    it("surfaces a write failure instead of pretending success", async () => {
        const wrapper = await mountWithMemory();
        apiMock.createAgentMemory.mockRejectedValue(new Error("boom"));

        await wrapper
            .get(`[data-testid="agent-memory-create-open-${PRINCIPAL_ID}"]`)
            .trigger("click");
        // 同上——自等对话框挂载，不依赖兄弟用例的 flush。
        await flushPromises();
        await wrapper
            .get(`[data-testid="agent-memory-create-content-${PRINCIPAL_ID}"]`)
            .setValue("会失败的写入");
        await wrapper
            .get(`[data-testid="agent-memory-create-save-${PRINCIPAL_ID}"]`)
            .trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-memory-action-error"]').exists()).toBe(true);
    });

    it("toggles memory off through the shared Switch and merges the existing contextPolicy", async () => {
        const wrapper = await mountWithMemory();
        apiMock.updateAgentPrincipalContextPolicy.mockResolvedValue(undefined);

        await wrapper.get(`[data-testid="agent-memory-enabled-${PRINCIPAL_ID}"]`).trigger("click");
        await flushPromises();

        expect(apiMock.updateAgentPrincipalContextPolicy).toHaveBeenCalledWith(PRINCIPAL_ID, {
            window: 5,
            memory: { policyVersion: 1, enabled: false },
        });
    });

    it("requests the archived view when 显示已归档 is on, and renders origin only when present", async () => {
        const wrapper = await mountWithMemory();

        // origin chip：有 origin 的行渲染，缺字段的行不渲染（不上默认值）。
        expect(wrapper.get('[data-testid="agent-memory-origin-memory-1"]').text()).toContain(
            "手动",
        );
        expect(wrapper.find('[data-testid="agent-memory-origin-memory-2"]').exists()).toBe(false);

        await wrapper
            .get(`[data-testid="agent-memory-show-archived-${PRINCIPAL_ID}"]`)
            .trigger("click");
        await flushPromises();

        expect(apiMock.getWorkspaceAgentMemories).toHaveBeenLastCalledWith(
            PRINCIPAL_ID,
            WORKSPACE_ID,
            "all",
        );
    });
});

// ── 角色 / 技能区块（列表 + 绑定/解绑 + 409 三类码 + 无硬编码中文） ──────────
