import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import type { VueWrapper } from "@vue/test-utils";
import { nextTick } from "vue";
import { createPinia } from "pinia";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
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

const CREATE_ACCOUNT_MISSING = {
    userId: "99999999-9999-4999-8999-999999999999",
    instanceCapabilities: [],
    instancePermissions: [{ actionClass: "READ", resource: "*" }],
    workspaces: [],
};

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

function expandedAgentRow(wrapper: VueWrapper, principalId: string) {
    return wrapper.get(`[data-testid="workspace-agent-expanded-${principalId}"]`);
}

/**
 * 快照原子从「首屏平铺」改成「摘要 + 折叠」，折叠态由 reka `CollapsibleContent`
 * 卸载节点。断言要分别证明「折叠态看不到单条原子」与「展开后逐条可见」两面。
 */
async function expandFrozenCap(wrapper: VueWrapper, principalId: string): Promise<void> {
    const toggle = wrapper.get(`[data-testid="workspace-agent-cap-toggle-${principalId}"]`);
    await toggle.trigger("click");
    await nextTick();
    await flushPromises();
}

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

describe("WorkspaceAgentsPanel roles & skills", () => {
    const PRINCIPAL_ID = "dddddddd-dddd-4ddd-8ddd-dddddddddddd";
    const rbacAgent = {
        principalId: PRINCIPAL_ID,
        name: "rbac agent",
        templateId: null,
        templateName: null,
        createdAt: "2026-11-02T00:00:00Z",
        permissionsSnapshot: [],
        bound: true,
        disabled: false,
    };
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
    beforeEach(() => {
        apiMock.getWorkspaceAgents.mockResolvedValue([rbacAgent]);
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_MANAGE);
        apiMock.getAgentRoles.mockResolvedValue([
            {
                bindingId: "binding-system",
                roleId: "role-seed",
                name: "AGENT_SPAWNER",
                atomSummary: ["instance_admin"],
            },
            {
                bindingId: "binding-editor",
                roleId: "role-editor",
                name: "WS_EDITOR",
            },
        ]);
        apiMock.getAgentSkills.mockResolvedValue([
            {
                bindingId: "skill-binding-1",
                skillId: "skill-1",
                name: "contract-review",
                tokenEstimate: 1200,
            },
            {
                bindingId: "skill-binding-instance",
                skillId: "skill-instance",
                name: "instance-review",
            },
        ]);
    });

    it("lists bound roles read-only in the expanded members row", async () => {
        const wrapper = await mountOpenedPanel();
        const row = expandedAgentRow(wrapper, PRINCIPAL_ID);
        const roles = row.get(`[data-testid="agent-roles-readonly-${PRINCIPAL_ID}"]`);

        expect(roles.text()).toContain("AGENT_SPAWNER");
        expect(roles.text()).toContain("WS_EDITOR");
        expect(apiMock.getAgentRoles).toHaveBeenCalledWith(WORKSPACE_ID, PRINCIPAL_ID);
        expect(row.find(`[data-testid="agent-role-bind-${PRINCIPAL_ID}"]`).exists()).toBe(false);
        expect(row.find(`[data-testid="agent-role-unbind-binding-system"]`).exists()).toBe(false);
        expect(apiMock.unbindAgentRole).not.toHaveBeenCalled();
    });

    it("does not expose role selection or binding mutations on the members table", async () => {
        const wrapper = await mountOpenedPanel();
        const row = expandedAgentRow(wrapper, PRINCIPAL_ID);

        expect(row.find(`[data-testid="agent-role-select-${PRINCIPAL_ID}"]`).exists()).toBe(false);
        expect(row.find(`[data-testid="agent-role-bind-${PRINCIPAL_ID}"]`).exists()).toBe(false);
        expect(row.find('[data-testid="agent-rbac-action-error"]').exists()).toBe(false);
        expect(apiMock.bindAgentRole).not.toHaveBeenCalled();
        expect(apiMock.listPresets).not.toHaveBeenCalled();
    });

    it("keeps subject role mutation behind the /members link", async () => {
        const wrapper = await mountOpenedPanel();
        const row = expandedAgentRow(wrapper, PRINCIPAL_ID);
        const link = row.get(`[data-testid="agent-skills-edit-link-${PRINCIPAL_ID}"]`);

        expect(link.text()).toBe(i18n.global.t("workspace.agentCandidatesCreateLink"));
        expect(link.find("a").attributes("href")).toBe("/members");
        expect(row.find(`[data-testid="agent-role-bind-${PRINCIPAL_ID}"]`).exists()).toBe(false);
        expect(apiMock.bindAgentRole).not.toHaveBeenCalled();
    });

    it("keeps the expanded row role text free of raw atom and binding metadata", async () => {
        const wrapper = await mountOpenedPanel();
        const roles = expandedAgentRow(wrapper, PRINCIPAL_ID).get(
            `[data-testid="agent-roles-readonly-${PRINCIPAL_ID}"]`,
        );

        expect(roles.text()).not.toContain("instance_admin");
        expect(roles.text()).not.toContain("binding-system");
        expect(roles.text()).not.toContain("role-seed");
    });

    it("shows a skill read failure without falling back to an empty write surface", async () => {
        apiMock.getAgentSkills.mockRejectedValue(
            new ApiError({
                status: 403,
                code: "WORKSPACE_FORBIDDEN",
                requestId: "test-request",
            }),
        );
        const wrapper = await mountOpenedPanel();
        const row = expandedAgentRow(wrapper, PRINCIPAL_ID);

        expect(row.find(`[data-testid="agent-skills-failed-${PRINCIPAL_ID}"]`).exists()).toBe(true);
        expect(row.find(`[data-testid="agent-skill-bind-${PRINCIPAL_ID}"]`).exists()).toBe(false);
        expect(row.find(`[data-testid="agent-skills-readonly-${PRINCIPAL_ID}"]`).exists()).toBe(
            false,
        );
    });

    it("lists bound skills read-only in the expanded members row", async () => {
        const wrapper = await mountOpenedPanel();
        const row = expandedAgentRow(wrapper, PRINCIPAL_ID);
        const skills = row.get(`[data-testid="agent-skills-readonly-${PRINCIPAL_ID}"]`);

        expect(skills.text()).toContain("contract-review");
        expect(skills.text()).toContain("instance-review");
        expect(row.find(`[data-testid="agent-skill-unbind-skill-binding-1"]`).exists()).toBe(false);
        expect(row.find(`[data-testid="agent-skill-bind-${PRINCIPAL_ID}"]`).exists()).toBe(false);
        expect(apiMock.unbindAgentSkill).not.toHaveBeenCalled();
    });

    it("reads each subject role and skill face once when the row expands", async () => {
        const wrapper = await mountOpenedPanel();

        expect(apiMock.getAgentRoles).toHaveBeenCalledTimes(1);
        expect(apiMock.getAgentSkills).toHaveBeenCalledTimes(1);
        expect(apiMock.getAgentRoles).toHaveBeenCalledWith(WORKSPACE_ID, PRINCIPAL_ID);
        expect(apiMock.getAgentSkills).toHaveBeenCalledWith(WORKSPACE_ID, PRINCIPAL_ID);
        expect(
            expandedAgentRow(wrapper, PRINCIPAL_ID)
                .find('[data-testid="agent-skills-label-' + PRINCIPAL_ID + '"]')
                .exists(),
        ).toBe(true);
    });

    it("keeps the read-only subject lists visible without MANAGE_WORKSPACE_AGENTS", async () => {
        apiMock.getSelfPermissions.mockResolvedValue(CREATE_ACCOUNT_MISSING);
        const wrapper = await mountOpenedPanel();
        const row = expandedAgentRow(wrapper, PRINCIPAL_ID);

        expect(row.find(`[data-testid="agent-roles-readonly-${PRINCIPAL_ID}"]`).exists()).toBe(
            true,
        );
        expect(row.find(`[data-testid="agent-skills-readonly-${PRINCIPAL_ID}"]`).exists()).toBe(
            true,
        );
        expect(row.find(`[data-testid="agent-role-bind-${PRINCIPAL_ID}"]`).exists()).toBe(false);
        expect(row.find(`[data-testid="agent-skill-bind-${PRINCIPAL_ID}"]`).exists()).toBe(false);
    });

    it("has no hardcoded CJK copy outside comments (i18n is the single source)", () => {
        const source = readFileSync(
            resolve(process.cwd(), "src/features/workspace/components/WorkspaceAgentsPanel.vue"),
            "utf8",
        );
        const stripped = source
            .replace(/<!--[\s\S]*?-->/g, "")
            .replace(/\/\*[\s\S]*?\*\//g, "")
            .replace(/\/\/[^\n]*/g, "");
        const cjk = stripped.match(/[\u4e00-\u9fff]/g);
        expect(cjk, `hardcoded CJK: ${cjk?.slice(0, 6).join("") ?? ""}`).toBeNull();
    });
});

// ── permissionsSnapshot 不是权限真源 ─────────────────────
// 事实依据：公开读面只给 permissionsSnapshot + capSource（CP WorkspaceAgentController:294-297），
// 真源 resolveCapFor 是 CP 内部求值、无公开读面 ⇒ UI 只能**标注来源**，不得声称「这就是当前权限」。
// 空数组的语义由 CP 自己的 capSource 决定：baseline = 跟随角色基线，不是「无工具权限」。
describe("WorkspaceAgentsPanel cap snapshot provenance", () => {
    const base = {
        principalId: "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
        name: "snapshot agent",
        templateId: null,
        templateName: null,
        createdAt: "2026-11-05T00:00:00Z",
        bound: true,
        disabled: false,
    };
    const atoms = [
        { actionClass: "file_read", resource: "workspace" },
        { actionClass: "file_write", resource: "workspace" },
    ];
    const tt = (key: string) => i18n.global.t(key);
    async function mountWith(row: Record<string, unknown>) {
        apiMock.getWorkspaceAgents.mockResolvedValue([row]);
        return mountOpenedPanel();
    }
    const sourceBadge = (wrapper: VueWrapper) =>
        wrapper.find(`[data-testid="workspace-agent-cap-source-${base.principalId}"]`);

    it("labels the badges as a frozen snapshot and keeps every atom visible", async () => {
        const wrapper = await mountWith({
            ...base,
            permissionsSnapshot: atoms,
            capSource: "explicit",
        });
        expect(wrapper.get('[data-testid="workspace-agent-cap-label"]').text()).toBe(
            tt("workspace.agentCapSnapshotLabel"),
        );
        expect(sourceBadge(wrapper).text()).toBe(tt("workspace.agentCapExplicit"));

        // 折叠态：只有摘要 + 来源两条徽标，单条原子（含 ` · ` 分隔）不可见。
        const collapsed = wrapper.get('[data-testid="workspace-agent-cap"]');
        expect(collapsed.get('[data-testid="workspace-agent-cap-summary"]').text()).toBe(
            i18n.global.t("workspaceAgents.frozenCapSummary", { count: atoms.length }),
        );
        expect(collapsed.findAll("span.rounded.border")).toHaveLength(2);
        expect(collapsed.text()).not.toContain("·");

        // 标注不是把信息藏起来：展开后两条原子徽标 + 摘要 + 来源徽标都在。
        await expandFrozenCap(wrapper, base.principalId);
        const cap = wrapper.get('[data-testid="workspace-agent-cap"]');
        expect(cap.findAll("span.rounded.border")).toHaveLength(atoms.length + 2);
        expect(cap.text()).toContain("·");
    });

    it("baseline + empty snapshot reads as inherit, never as 'no tool permissions'", async () => {
        const wrapper = await mountWith({
            ...base,
            permissionsSnapshot: [],
            capSource: "baseline",
        });
        expect(sourceBadge(wrapper).text()).toBe(tt("workspace.agentCapInherit"));
        expect(wrapper.find('[data-testid="workspace-agent-cap-empty"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="workspace-agent-cap"]').text()).not.toContain(
            tt("workspace.noAgentCapabilities"),
        );
    });

    it("explicit + empty snapshot still reads as zero cap (no weakening)", async () => {
        const wrapper = await mountWith({
            ...base,
            permissionsSnapshot: [],
            capSource: "explicit",
        });
        expect(wrapper.get('[data-testid="workspace-agent-cap-empty"]').text()).toBe(
            tt("workspace.noAgentCapabilities"),
        );
        expect(sourceBadge(wrapper).text()).toBe(tt("workspace.agentCapExplicit"));
    });

    it("a response without capSource invents no provenance", async () => {
        const wrapper = await mountWith({ ...base, permissionsSnapshot: [] });
        expect(sourceBadge(wrapper).exists()).toBe(false);
        expect(wrapper.get('[data-testid="workspace-agent-cap-empty"]').text()).toBe(
            tt("workspace.noAgentCapabilities"),
        );
    });

    it("baseline with recorded atoms still shows them plus the inherit provenance", async () => {
        const wrapper = await mountWith({
            ...base,
            permissionsSnapshot: atoms,
            capSource: "baseline",
        });
        expect(sourceBadge(wrapper).text()).toBe(tt("workspace.agentCapInherit"));
        // 折叠态：继承来源可见，但单条原子不在首屏。
        const collapsed = wrapper.get('[data-testid="workspace-agent-cap"]');
        expect(collapsed.text()).not.toContain("·");
        expect(collapsed.get('[data-testid="workspace-agent-cap-summary"]').text()).toBe(
            i18n.global.t("workspaceAgents.frozenCapSummary", { count: atoms.length }),
        );

        await expandFrozenCap(wrapper, base.principalId);
        expect(
            wrapper.get('[data-testid="workspace-agent-cap"]').findAll("span.rounded.border"),
        ).toHaveLength(atoms.length + 2);
        expect(wrapper.find('[data-testid="workspace-agent-cap-empty"]').exists()).toBe(false);
    });
});

/**
 * **live 生效权限面**。判据的核心不是「有没有渲染」，而是
 * **它与快照分得开**：夹具刻意让 live ≠ snapshot（两个方向都有），并断言两面**同时**各自显示自己的值。
 * 只断言「live 面存在」的话，把快照换个字段名喂进来也能绿（空断言）。
 */
