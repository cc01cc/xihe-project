import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import type { VueWrapper } from "@vue/test-utils";
import { nextTick } from "vue";
import { createPinia } from "pinia";
import { i18n } from "../../../../i18n";
import { ApiError } from "../../../../composables/api";
import { expectNoInternalFacts } from "../../../../test-utils/copyAsserts";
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

function mainRow(wrapper: VueWrapper, principalId: string) {
    return wrapper.get(`[data-testid="workspace-agent-${principalId}"]`);
}

function expandedAgentRow(wrapper: VueWrapper, principalId: string) {
    return wrapper.get(`[data-testid="workspace-agent-expanded-${principalId}"]`);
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

describe("WorkspaceAgentsPanel deep-link expansion", () => {
    const PRINCIPAL_ID = "12121212-1212-4212-8212-121212121212";
    const MISSING_ID = "34343434-3434-4434-8434-343434343434";
    const agent = {
        principalId: PRINCIPAL_ID,
        name: "deep link agent",
        templateId: null,
        templateName: null,
        createdAt: "2026-11-15T00:00:00Z",
        permissionsSnapshot: [],
        bound: true,
        disabled: false,
        roleIds: [],
    };

    async function mountWithDeepLink(target: string | null) {
        routeState.query = target ? { agent: target } : {};
        const wrapper = mountTracked({
            attachTo: document.body,
            global: {
                plugins: [i18n, createPinia()],
                stubs: { RouterLink: { props: ["to"], template: '<a :href="to"><slot /></a>' } },
            },
        });
        await flushPromises();
        return wrapper;
    }

    beforeEach(() => {
        apiMock.getWorkspaceAgents.mockResolvedValue([agent]);
        apiMock.getWorkspaceAgentMemories.mockResolvedValue([]);
        apiMock.getAgentRoles.mockResolvedValue([]);
        apiMock.getAgentSkills.mockResolvedValue([]);
        apiMock.listPresets.mockResolvedValue([]);
        apiMock.getSkills.mockResolvedValue([]);
        apiMock.getWorkspaceSkills.mockResolvedValue([]);
    });

    it("expands memory + roles/skills of the deep-linked principal and scrolls its row into view", async () => {
        const scrollSpy = vi.fn<(options?: ScrollIntoViewOptions) => void>();
        (Element.prototype as unknown as { scrollIntoView: unknown }).scrollIntoView = scrollSpy;
        try {
            const wrapper = await mountWithDeepLink(PRINCIPAL_ID);

            // 记忆段：展开 + 读这个主体（不是"面板顶"）
            expect(
                wrapper
                    .get(`[data-testid="agent-memory-toggle-${PRINCIPAL_ID}"]`)
                    .attributes("aria-expanded"),
            ).toBe("true");
            expect(apiMock.getWorkspaceAgentMemories).toHaveBeenCalledWith(
                PRINCIPAL_ID,
                WORKSPACE_ID,
            );
            expect(wrapper.find('[data-testid="agent-memory-partitions"]').exists()).toBe(true);
            expect(wrapper.find('[data-testid="agent-memory-injection-preference"]').exists()).toBe(
                true,
            );
            // 角色 / 技能段：同一主体，且两条只读列表都读过
            const row = expandedAgentRow(wrapper, PRINCIPAL_ID);
            expect(row.find(`[data-testid="agent-roles-readonly-${PRINCIPAL_ID}"]`).exists()).toBe(
                true,
            );
            expect(row.find(`[data-testid="agent-skills-readonly-${PRINCIPAL_ID}"]`).exists()).toBe(
                true,
            );
            expect(apiMock.getAgentRoles).toHaveBeenCalledWith(WORKSPACE_ID, PRINCIPAL_ID);
            expect(apiMock.getAgentSkills).toHaveBeenCalledWith(WORKSPACE_ID, PRINCIPAL_ID);
            // 权限段（管理者）：live 生效权限读一次
            expect(apiMock.getWorkspaceAgentEffectiveCap).toHaveBeenCalledWith(
                WORKSPACE_ID,
                PRINCIPAL_ID,
            );
            // 落地不是停在面板顶：行被滚进视口
            expect(scrollSpy).toHaveBeenCalledTimes(1);
        } finally {
            delete (Element.prototype as unknown as { scrollIntoView?: unknown }).scrollIntoView;
        }
    });

    it("without MANAGE_WORKSPACE_AGENTS the deep link still opens the read-only sections but never the cap editor", async () => {
        apiMock.getSelfPermissions.mockResolvedValue(CREATE_ACCOUNT_MISSING);
        const wrapper = await mountWithDeepLink(PRINCIPAL_ID);

        expect(
            wrapper
                .get(`[data-testid="agent-memory-toggle-${PRINCIPAL_ID}"]`)
                .attributes("aria-expanded"),
        ).toBe("true");
        expect(
            wrapper.find(`[data-testid="workspace-agent-save-cap-${PRINCIPAL_ID}"]`).exists(),
        ).toBe(false);
        expect(apiMock.getWorkspaceAgentEffectiveCap).not.toHaveBeenCalled();
    });

    it("a principal outside this workspace expands nothing (no guessing, no partial state)", async () => {
        const wrapper = await mountWithDeepLink(MISSING_ID);

        expect(
            wrapper
                .get(`[data-testid="workspace-agent-expand-${PRINCIPAL_ID}"]`)
                .attributes("aria-expanded"),
        ).toBe("false");
        expect(
            wrapper.find(`[data-testid="workspace-agent-expanded-${PRINCIPAL_ID}"]`).exists(),
        ).toBe(false);
        expect(wrapper.find(`[data-testid="agent-memory-toggle-${PRINCIPAL_ID}"]`).exists()).toBe(
            false,
        );
        expect(apiMock.getWorkspaceAgentMemories).not.toHaveBeenCalled();
        expect(apiMock.getAgentRoles).not.toHaveBeenCalled();
        expect(apiMock.getWorkspaceAgentEffectiveCap).not.toHaveBeenCalled();
    });
});

// ── 记忆开关的契约口径（缺省 = 关；整对象合并；读失败不画成开/关）────────────────
// 旧实现 `memoryEnabled = contextPolicy.memory.enabled !== false` + 注释「缺省=启用」与契约
// 「缺省 false」相反 ⇒ 新主体 CP 判关、UI 画开，用户以为已开而实际从未打开。
describe("WorkspaceAgentsPanel memory toggle contract", () => {
    const PRINCIPAL_ID = "abababab-abab-4bab-8bab-abababababab";
    const SWITCH = `[data-testid="agent-memory-enabled-${PRINCIPAL_ID}"]`;
    const NO_TYPES = `[data-testid="agent-memory-no-types-${PRINCIPAL_ID}"]`;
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

    function agentRow(contextPolicy: Record<string, unknown> | null) {
        return {
            principalId: PRINCIPAL_ID,
            name: "memory agent",
            templateId: null,
            templateName: null,
            createdAt: "2026-11-02T00:00:00Z",
            permissionsSnapshot: [],
            bound: true,
            disabled: false,
            contextPolicy,
        };
    }

    /**
     * 「启用记忆」开关读的是 `memoryAgent`（**当前展开的那个主体**），所以必须先展开记忆段再断言；
     * 未展开时 `memoryAgent` 为 null，开关会恒显示"关"——那是"没在看在"而不是"关着"。
     */
    async function mountWithPolicy(contextPolicy: Record<string, unknown> | null) {
        apiMock.getSelfPermissions.mockResolvedValue(MEMORY_WRITE_GRANTED);
        apiMock.getWorkspaceAgents.mockResolvedValue([agentRow(contextPolicy)]);
        const wrapper = await mountOpenedPanel();
        await wrapper.get(`[data-testid="agent-memory-toggle-${PRINCIPAL_ID}"]`).trigger("click");
        await flushPromises();
        return wrapper;
    }

    it("contextPolicy 为 null ⇒ 开关是「关」（契约：null = memory off，缺省 false）", async () => {
        const wrapper = await mountWithPolicy(null);

        // 判据 ③（卡面）：把判定改回 `!== false`，这条必红。
        expect(wrapper.get(SWITCH).attributes("data-state")).toBe("unchecked");
    });

    it("没有 memory 段 ⇒ 也是「关」（不信「缺省=启用」这条自造默认）", async () => {
        const wrapper = await mountWithPolicy({ window: 5 });

        expect(wrapper.get(SWITCH).attributes("data-state")).toBe("unchecked");
    });

    it("{memory:{enabled:true}} ⇒ 开关是「开」（两侧读数一致的另一半）", async () => {
        const wrapper = await mountWithPolicy({ memory: { enabled: true } });

        expect(wrapper.get(SWITCH).attributes("data-state")).toBe("checked");
    });

    it("切换开关时整对象合并：writeMode / passive / types 与顶层键一个都不丢", async () => {
        const wrapper = await mountWithPolicy({
            window: 5,
            memory: { enabled: true, writeMode: "tool", passive: "summary", types: ["fact"] },
        });
        apiMock.updateAgentPrincipalContextPolicy.mockResolvedValue(undefined);

        await wrapper.get(SWITCH).trigger("click");
        await flushPromises();

        // `contextPolicy` 是整对象替换 ⇒ 只发 {memory:{enabled}} 会把其余键清掉。
        expect(apiMock.updateAgentPrincipalContextPolicy).toHaveBeenCalledWith(PRINCIPAL_ID, {
            window: 5,
            memory: { enabled: false, writeMode: "tool", passive: "summary", types: ["fact"] },
        });
    });

    it("开着但 types 为空 ⇒ 开关仍是开，另给「实际不写入」的提示（不画成关）", async () => {
        const wrapper = await mountWithPolicy({ memory: { enabled: true, types: [] } });

        expect(wrapper.get(SWITCH).attributes("data-state")).toBe("checked");
        const hint = wrapper.get(NO_TYPES).text();
        expect(hint).toBe(i18n.global.t("workspace.agentMemoryNoTypes"));
        // 同一套文案纪律（公共件，按键组调用）：不把契约细节写进用户文案。
        expectNoInternalFacts(hint, "workspace.agentMemoryNoTypes");
    });

    it("选了类型 ⇒ 不出现该提示", async () => {
        const wrapper = await mountWithPolicy({ memory: { enabled: true, types: ["fact"] } });

        expect(wrapper.find(NO_TYPES).exists()).toBe(false);
    });

    it("列表读失败 ⇒ 不渲染成「开」也不渲染成「关」（没有开关可点）", async () => {
        apiMock.getSelfPermissions.mockResolvedValue(MEMORY_WRITE_GRANTED);
        // 用普通 Error（不是 ApiError）⇒ 落 `t("workspace.agentLoadFailed")` 分支，拿到本地化文案。
        apiMock.getWorkspaceAgents.mockRejectedValue(new Error("boom"));

        const wrapper = await mountOpenedPanel();

        expect(wrapper.find('[data-testid^="agent-memory-enabled-"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="agent-error"]').text()).toContain(
            i18n.global.t("workspace.agentLoadFailed"),
        );
    });
});

describe("WorkspaceAgentsPanel 委派的子会话（workspace 级权威读面）", () => {
    const PRINCIPAL_ID = "cdcdcdcd-cdcd-4dcd-8dcd-cdcdcdcdcdcd";
    const TOGGLE = `[data-testid="agent-delegated-toggle-${PRINCIPAL_ID}"]`;
    const COUNT = `[data-testid="agent-delegated-count-${PRINCIPAL_ID}"]`;
    const FORBIDDEN = `[data-testid="agent-delegated-forbidden-${PRINCIPAL_ID}"]`;
    const PANEL = `[data-testid="agent-delegated-panel-${PRINCIPAL_ID}"]`;
    const REDACTED_ROW_ID = "11111111-1111-4111-8111-111111111111";

    function agentRow() {
        return {
            principalId: PRINCIPAL_ID,
            name: "delegating agent",
            templateId: null,
            templateName: null,
            createdAt: "2026-11-17T00:00:00Z",
            permissionsSnapshot: [],
            bound: true,
            disabled: false,
            contextPolicy: null,
        };
    }

    function view(overrides: Record<string, unknown> = {}) {
        return {
            workspaceId: WORKSPACE_ID,
            principalId: PRINCIPAL_ID,
            depth: "all",
            includeArchived: false,
            counts: { all: 1, direct: 1 },
            sessions: [
                {
                    id: REDACTED_ROW_ID,
                    parentSessionId: "22222222-2222-4222-8222-222222222222",
                    depth: 1,
                    direct: true,
                    readable: true,
                    title: "可读的委派",
                    archived: false,
                    runStatus: "running",
                    active: true,
                    spawnedAt: "2026-11-17T00:00:00Z",
                },
            ],
            truncated: false,
            limit: 100,
            ...overrides,
        };
    }

    async function mountExpanded() {
        apiMock.getWorkspaceAgents.mockResolvedValue([agentRow()]);
        const wrapper = await mountOpenedPanel();
        await wrapper.get(TOGGLE).trigger("click");
        await flushPromises();
        return wrapper;
    }

    it("数字取 counts.all（不被 limit 截断），并同时给出「其中直接委派」", async () => {
        apiMock.listWorkspaceAgentSpawnSessions.mockResolvedValue(
            view({ counts: { all: 7, direct: 2 }, truncated: true, limit: 1 }),
        );
        const wrapper = await mountExpanded();

        expect(apiMock.listWorkspaceAgentSpawnSessions).toHaveBeenCalledWith(
            WORKSPACE_ID,
            PRINCIPAL_ID,
            { includeArchived: false },
        );
        // 判据：把渲染改成 sessions.length（=1）这条必红 —— limit 截断行，绝不截断数字。
        expect(wrapper.get(COUNT).text()).toBe(
            i18n.global.t("workspace.agentDelegatedCount", { count: 7 }),
        );
        expect(wrapper.get(`[data-testid="agent-delegated-direct-${PRINCIPAL_ID}"]`).text()).toBe(
            i18n.global.t("workspace.agentDelegatedDirectCount", { count: 2 }),
        );
    });

    it("不可读行只显示「该会话对你不可见」并说明只显示数量，计数仍诚实", async () => {
        apiMock.listWorkspaceAgentSpawnSessions.mockResolvedValue(
            view({ sessions: [{ ...view().sessions[0], readable: false, title: null }] }),
        );
        const wrapper = await mountExpanded();

        const panel = wrapper.get(PANEL);
        expect(panel.text()).toContain(i18n.global.t("workspace.agentDelegatedTitleHidden"));
        expect(panel.text()).toContain(i18n.global.t("workspace.agentDelegatedRedactedHint"));
        expect(panel.text()).not.toContain("可读的委派");
        // 两条不变量：内容面遮蔽 ≠ 计数面少报。
        expect(wrapper.get(COUNT).text()).toBe(
            i18n.global.t("workspace.agentDelegatedCount", { count: 1 }),
        );
    });

    it("403 ⇒ 明写「无权查看」，绝不渲染成 0 个", async () => {
        apiMock.listWorkspaceAgentSpawnSessions.mockRejectedValue(
            new ApiError({
                status: 403,
                code: "WORKSPACE_FORBIDDEN",
                detail: "not a member",
                requestId: "test-request",
            }),
        );
        const wrapper = await mountExpanded();

        expect(wrapper.get(FORBIDDEN).text()).toBe(
            i18n.global.t("workspace.agentDelegatedForbidden"),
        );
        expect(wrapper.find(COUNT).exists()).toBe(false);
        expect(wrapper.text()).not.toContain(
            i18n.global.t("workspace.agentDelegatedCount", { count: 0 }),
        );
    });

    it("其它失败 ⇒ 说「取不到」，同样不回落成 0", async () => {
        apiMock.listWorkspaceAgentSpawnSessions.mockRejectedValue(new Error("boom"));
        const wrapper = await mountExpanded();

        expect(wrapper.get('[data-testid="agent-delegated-failed"]').text()).toContain(
            i18n.global.t("workspace.agentDelegatedUnavailable"),
        );
        expect(wrapper.find(COUNT).exists()).toBe(false);
    });

    it("「含已归档」开关以 includeArchived=true 重新读，并在行上标「已归档」", async () => {
        const archivedRow = {
            ...view().sessions[0],
            id: "33333333-3333-4333-8333-333333333333",
            archived: true,
            readable: true,
            title: "归档的委派",
        };
        apiMock.listWorkspaceAgentSpawnSessions.mockResolvedValueOnce(view()).mockResolvedValueOnce(
            view({
                includeArchived: true,
                counts: { all: 2, direct: 2 },
                sessions: [view().sessions[0], archivedRow],
            }),
        );
        const wrapper = await mountExpanded();
        expect(
            wrapper
                .find(
                    '[data-testid="agent-delegated-row-archived-33333333-3333-4333-8333-333333333333"]',
                )
                .exists(),
        ).toBe(false);

        await wrapper
            .get(`[data-testid="agent-delegated-archived-toggle-${PRINCIPAL_ID}"]`)
            .trigger("click");
        await flushPromises();

        expect(apiMock.listWorkspaceAgentSpawnSessions).toHaveBeenCalledTimes(2);
        expect(apiMock.listWorkspaceAgentSpawnSessions).toHaveBeenLastCalledWith(
            WORKSPACE_ID,
            PRINCIPAL_ID,
            { includeArchived: true },
        );
        expect(
            wrapper
                .get(
                    '[data-testid="agent-delegated-row-archived-33333333-3333-4333-8333-333333333333"]',
                )
                .text(),
        ).toBe(i18n.global.t("workspace.agentDelegatedArchived"));
    });
});

// 卡片首屏不再平铺裸标识；标识只在「技术详情」展开后出现。
describe("WorkspaceAgentsPanel card copy", () => {
    const row = {
        principalId: "77777777-7777-4777-8777-777777777777",
        name: "helper",
        templateId: "11111111-2222-4333-8444-555555555555",
        templateName: "Starter",
        createdAt: "2026-11-02T00:00:00Z",
        permissionsSnapshot: [],
        bound: true,
        disabled: false,
    };
    const UUID = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i;
    // 32 位无连字符形态也要覆盖：只测 8-4-4-4-12 会漏掉另一种 UUID 投影。
    const BARE_UUID = /[0-9a-f]{32}/i;

    it("首屏行与展开区都不把裸 UUID / 模板 ID / 工作区 ID 当技术详情", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([row]);
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        const wrapper = mountTracked({
            attachTo: document.body,
            global: {
                plugins: [i18n, createPinia()],
                stubs: { RouterLink: { props: ["to"], template: '<a :href="to"><slot /></a>' } },
            },
        });
        await flushPromises();

        const card = mainRow(wrapper, row.principalId);
        expect(card.text(), "首屏行不得出现任何 36 位 UUID 形态").not.toMatch(UUID);
        expect(card.text(), "首屏行不得出现任何 32 位裸 hex 形态").not.toMatch(BARE_UUID);
        expect(card.text(), "首屏行不得重复工作区 ID").not.toContain(WORKSPACE_ID);
        expect(card.text(), "首屏行不得出现模板 ID").not.toContain(row.templateId);

        await wrapper
            .get(`[data-testid="workspace-agent-expand-toggle-${row.principalId}"]`)
            .trigger("click");
        await nextTick();
        await flushPromises();
        const details = expandedAgentRow(wrapper, row.principalId);
        expect(details.text()).not.toMatch(UUID);
        expect(details.text()).not.toMatch(BARE_UUID);
        expect(details.text()).not.toContain(row.templateId);
        expect(details.text()).not.toContain(WORKSPACE_ID);
        expect(details.find('[data-testid="workspace-agent-cap"]').exists()).toBe(true);
        expect(details.find('[data-testid="agent-memory-partitions"]').exists()).toBe(true);
    });
});
