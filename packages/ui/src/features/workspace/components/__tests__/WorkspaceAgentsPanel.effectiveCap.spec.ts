import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import type { VueWrapper } from "@vue/test-utils";
import { nextTick } from "vue";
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

describe("WorkspaceAgentsPanel live effective cap", () => {
    const PID_A = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1";
    const PID_B = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2";
    const GRANT_A = "g1f0c4d2-7b3e-4c55-8f10-aaaaaaaaaaa1";
    const GRANT_B = "g1f0c4d2-7b3e-4c55-8f10-aaaaaaaaaaa2";
    const CREDENTIAL_RESOURCE = "credential:11111111-2222-3333-4444-555555555555";
    const tt = (key: string) => i18n.global.t(key);
    const snapshotAtoms = [
        { actionClass: "file_read", resource: "workspace" },
        { actionClass: "file_write", resource: "workspace" },
        { actionClass: "credential_use", resource: CREDENTIAL_RESOURCE },
    ];
    // live 比快照**少一条**：绑定原子保留到主体生效上限（角色天花板里没有 credential_use）。
    const liveAtoms = [
        { actionClass: "file_read", resource: "workspace" },
        { actionClass: "file_write", resource: "workspace" },
    ];
    const row = (principalId: string, permissionsSnapshot: unknown[], capSource: string) => ({
        principalId,
        name: `agent-${principalId.slice(-4)}`,
        templateId: null,
        templateName: null,
        createdAt: "2026-11-02T00:00:00Z",
        permissionsSnapshot,
        capSource,
        bound: true,
        disabled: false,
    });
    const liveView = (over: Record<string, unknown> = {}) => ({
        principalId: PID_A,
        workspaceId: WORKSPACE_ID,
        effectiveCap: liveAtoms,
        capSource: { binding: "binding-snapshot" },
        provenance: {
            principalGrantIds: [GRANT_A],
            bindingGrantIds: [],
            grantSources: { [GRANT_A]: "role" },
        },
        defaultGrants: { readFace: ["workspace-member"] },
        bound: true,
        ...over,
    });
    async function mountRows(rows: unknown[], view: unknown) {
        apiMock.getWorkspaceAgents.mockResolvedValue(rows);
        apiMock.getWorkspaceAgentEffectiveCap.mockResolvedValue(view);
        return mountOpenedPanel();
    }
    async function openEditing(wrapper: VueWrapper, principalId: string) {
        await wrapper
            .get(`[data-testid="workspace-agent-edit-cap-${principalId}"]`)
            .trigger("click");
        await flushPromises();
    }
    const liveFace = (wrapper: VueWrapper) =>
        wrapper.get('[data-testid="workspace-agent-effective-cap"]');

    it("reads live once per opened detail, addressed by workspace + principal", async () => {
        const wrapper = await mountRows(
            [row(PID_A, snapshotAtoms, "explicit"), row(PID_B, liveAtoms, "explicit")],
            liveView(),
        );
        // 列表阶段**不发** live 请求（避免每行一次）。
        expect(apiMock.getWorkspaceAgentEffectiveCap).not.toHaveBeenCalled();
        await openEditing(wrapper, PID_A);
        expect(apiMock.getWorkspaceAgentEffectiveCap).toHaveBeenCalledTimes(1);
        expect(apiMock.getWorkspaceAgentEffectiveCap).toHaveBeenCalledWith(WORKSPACE_ID, PID_A);
    });

    it("live and snapshot coexist: live drops the over-ceiling atom, the other row keeps its snapshot", async () => {
        const wrapper = await mountRows(
            [row(PID_A, snapshotAtoms, "explicit"), row(PID_B, snapshotAtoms, "explicit")],
            liveView(),
        );
        await openEditing(wrapper, PID_A);
        expect(wrapper.get('[data-testid="workspace-agent-effective-cap-label"]').text()).toBe(
            tt("workspace.agentEffectiveCapLabel"),
        );
        const atoms = liveFace(wrapper).get('[data-testid="workspace-agent-effective-cap-atoms"]');
        // live 只有两条，且**不含**快照里那条超出天花板的 credential_use。
        expect(atoms.findAll("span.rounded.border")).toHaveLength(liveAtoms.length);
        expect(atoms.text()).not.toContain(CREDENTIAL_RESOURCE);

        // **另一行的快照面仍在**：折叠态首屏不显示单条原子，展开后仍按快照渲染三条
        // ⇒ live 没有覆盖快照（两者语义不同）。
        const otherSnapshot = wrapper.get(`[data-testid="workspace-agent-cap-source-${PID_B}"]`);
        expect(otherSnapshot.text()).toBe(tt("workspace.agentCapExplicit"));
        const capB = expandedAgentRow(wrapper, PID_B).get('[data-testid="workspace-agent-cap"]');
        expect(capB.text()).not.toContain("·");
        expect(capB.get('[data-testid="workspace-agent-cap-summary"]').text()).toBe(
            i18n.global.t("workspaceAgents.frozenCapSummary", { count: snapshotAtoms.length }),
        );
        await expandFrozenCap(wrapper, PID_B);
        expect(
            expandedAgentRow(wrapper, PID_B)
                .get('[data-testid="workspace-agent-cap"]')
                .findAll("span.rounded.border"),
        ).toHaveLength(snapshotAtoms.length + 2);
        expect(
            expandedAgentRow(wrapper, PID_B).get('[data-testid="workspace-agent-cap"]').text(),
        ).toContain(CREDENTIAL_RESOURCE);
    });

    it("binding-snapshot and role-binding render their own hit source and bound state", async () => {
        const bound = await mountRows([row(PID_A, snapshotAtoms, "explicit")], liveView());
        await openEditing(bound, PID_A);
        expect(
            bound.get(`[data-testid="workspace-agent-effective-cap-binding-${PID_A}"]`).text(),
        ).toBe(tt("workspace.agentEffectiveCapBindingSnapshot"));
        expect(
            bound.get(`[data-testid="workspace-agent-effective-cap-bound-${PID_A}"]`).text(),
        ).toBe(tt("workspace.agentEffectiveCapBound"));

        // 继承态：快照是 []，live 是角色天花板 ⇒ **live 比快照多**（第二个方向的 live ≠ snapshot）。
        const roleReach = await mountRows(
            [row(PID_A, [], "baseline")],
            liveView({
                capSource: { binding: "role-binding" },
                bound: false,
                provenance: {
                    principalGrantIds: [GRANT_A],
                    bindingGrantIds: [GRANT_B],
                    grantSources: { [GRANT_A]: "role", [GRANT_B]: "role" },
                },
            }),
        );
        await openEditing(roleReach, PID_A);
        expect(
            roleReach.get(`[data-testid="workspace-agent-effective-cap-binding-${PID_A}"]`).text(),
        ).toBe(tt("workspace.agentEffectiveCapBindingRole"));
        expect(
            roleReach.get(`[data-testid="workspace-agent-effective-cap-bound-${PID_A}"]`).text(),
        ).toBe(tt("workspace.agentEffectiveCapUnbound"));
        expect(
            roleReach
                .get('[data-testid="workspace-agent-effective-cap-atoms"]')
                .findAll("span.rounded.border"),
        ).toHaveLength(liveAtoms.length);
    });

    it("provenance shows both grant-row counts and the ids themselves", async () => {
        const wrapper = await mountRows(
            [row(PID_A, snapshotAtoms, "explicit")],
            liveView({
                provenance: {
                    principalGrantIds: [GRANT_A],
                    bindingGrantIds: [GRANT_B],
                    grantSources: { [GRANT_A]: "role", [GRANT_B]: "role" },
                },
            }),
        );
        await openEditing(wrapper, PID_A);
        const provenance = wrapper.get('[data-testid="workspace-agent-effective-cap-provenance"]');
        expect(provenance.text()).toContain(tt("workspace.agentEffectiveCapProvenancePrincipal"));
        expect(provenance.text()).toContain(tt("workspace.agentEffectiveCapProvenanceBinding"));
        const ids = wrapper.get('[data-testid="workspace-agent-effective-cap-provenance-ids"]');
        expect(ids.text()).toContain(GRANT_A);
        expect(ids.text()).toContain(GRANT_B);
        expect(wrapper.get('[data-testid="workspace-agent-effective-cap-read-face"]').text()).toBe(
            tt("workspace.agentEffectiveCapReadFace"),
        );
    });

    it("a grant id with no grantSources key still renders, labelled 来源未知", async () => {
        const wrapper = await mountRows(
            [row(PID_A, snapshotAtoms, "explicit")],
            liveView({
                provenance: {
                    principalGrantIds: [GRANT_A, GRANT_B],
                    bindingGrantIds: [],
                    // 只给第一条的来源；第二条缺键（旧 CP / 契约漂移）。
                    grantSources: { [GRANT_A]: "role" },
                },
            }),
        );
        await openEditing(wrapper, PID_A);
        const ids = wrapper.get('[data-testid="workspace-agent-effective-cap-provenance-ids"]');
        // 缺标签不许过滤掉这条 grant：两个 id 都在。
        expect(ids.findAll("code")).toHaveLength(2);
        expect(ids.text()).toContain(GRANT_B);
        const sources = wrapper.findAll(
            '[data-testid="workspace-agent-effective-cap-provenance-source"]',
        );
        expect(sources).toHaveLength(2);
        expect(sources[0].text()).toBe(tt("workspace.agentEffectiveCapSource.role"));
        expect(sources[1].text()).toBe(tt("workspace.agentEffectiveCapSource.unknown"));
    });

    it("an out-of-vocabulary source keeps the grant and shows the raw value plus 来源未知", async () => {
        const wrapper = await mountRows(
            [row(PID_A, snapshotAtoms, "explicit")],
            liveView({
                provenance: {
                    principalGrantIds: [GRANT_A],
                    bindingGrantIds: [],
                    grantSources: { [GRANT_A]: "mystery" },
                },
            }),
        );
        await openEditing(wrapper, PID_A);
        const ids = wrapper.get('[data-testid="workspace-agent-effective-cap-provenance-ids"]');
        expect(ids.findAll("code")).toHaveLength(1);
        const source = wrapper.get(
            '[data-testid="workspace-agent-effective-cap-provenance-source"]',
        );
        // 词表外值原样直出，再追加「来源未知」——不回落成任何已知来源，也不隐藏该行。
        expect(source.text()).toContain("mystery");
        expect(source.text()).toContain(tt("workspace.agentEffectiveCapSource.unknown"));
    });

    it("the same grant id in both arrays renders exactly once", async () => {
        const wrapper = await mountRows(
            [row(PID_A, snapshotAtoms, "explicit")],
            liveView({
                provenance: {
                    principalGrantIds: [GRANT_A],
                    bindingGrantIds: [GRANT_A],
                    grantSources: { [GRANT_A]: "role" },
                },
            }),
        );
        await openEditing(wrapper, PID_A);
        const ids = wrapper.get('[data-testid="workspace-agent-effective-cap-provenance-ids"]');
        expect(ids.findAll("code")).toHaveLength(1);
    });

    it("a failed live read is shown as a failure, never silently replaced by the snapshot", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([row(PID_A, snapshotAtoms, "explicit")]);
        apiMock.getWorkspaceAgentEffectiveCap.mockRejectedValue(
            new ApiError({
                status: 403,
                code: "FORBIDDEN",
                requestId: "test-request",
            }),
        );
        const wrapper = await mountOpenedPanel();
        await openEditing(wrapper, PID_A);
        expect(wrapper.get('[data-testid="workspace-agent-effective-cap-error"]').text()).toBe(
            `${tt("workspace.agentEffectiveCapForbidden")}（FORBIDDEN）`,
        );
        // 失败时**不渲染原子面**（回落快照会让「读了 live」与「显示快照」分不开）。
        expect(wrapper.find('[data-testid="workspace-agent-effective-cap-atoms"]').exists()).toBe(
            false,
        );
        // 也不写面板级 error（那是列表加载失败的位置）。
        expect(wrapper.find('[data-testid="workspace-agents-error"]').exists()).toBe(false);
    });

    it("switching to another principal replaces the live face instead of flashing the previous one", async () => {
        const wrapper = await mountRows(
            [row(PID_A, snapshotAtoms, "explicit"), row(PID_B, liveAtoms, "explicit")],
            liveView(),
        );
        await openEditing(wrapper, PID_A);
        expect(
            wrapper.get('[data-testid="workspace-agent-effective-cap-provenance-ids"]').text(),
        ).toContain(GRANT_A);
        apiMock.getWorkspaceAgentEffectiveCap.mockResolvedValue(
            liveView({
                principalId: PID_B,
                provenance: {
                    principalGrantIds: [GRANT_B],
                    bindingGrantIds: [],
                    grantSources: { [GRANT_B]: "role" },
                },
            }),
        );
        await openEditing(wrapper, PID_B);
        const ids = wrapper.get('[data-testid="workspace-agent-effective-cap-provenance-ids"]');
        expect(ids.text()).toContain(GRANT_B);
        expect(ids.text()).not.toContain(GRANT_A);
        expect(apiMock.getWorkspaceAgentEffectiveCap).toHaveBeenCalledTimes(2);
    });
});
// ── 深链 `?agent=<pid>` 的**落地端** ─────────────────────────
// 判据④要的是「落地页能展开目标主体，不是只到面板顶」。面板不读 URL（三个宿主里两个没有
// 路由），所以这条行为只能由 `expandPrincipalId` prop 驱动 —— 这里钉的就是它展开哪几段、
// 以及**深链不能绕过写面门禁**。
