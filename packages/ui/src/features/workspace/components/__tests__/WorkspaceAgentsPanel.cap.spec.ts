import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import type { VueWrapper } from "@vue/test-utils";
import { nextTick } from "vue";
import { createPinia } from "pinia";
import { i18n } from "../../../../i18n";
import { ApiError, api } from "../../../../composables/api";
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
const USER_TIER_ONLY = {
    userId: "99999999-9999-4999-8999-999999999999",
    instanceCapabilities: ["MEMORY_WRITE_SELF"],
    instancePermissions: [{ actionClass: "MEMORY_WRITE_SELF", resource: "*" }],
    workspaces: [],
};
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

describe("WorkspaceAgentsPanel cap editing", () => {
    const capAgent = {
        principalId: "ffffffff-ffff-4fff-8fff-ffffffffffff",
        name: "capped agent",
        templateId: null,
        templateName: null,
        createdAt: "2026-11-05T00:00:00Z",
        permissionsSnapshot: [],
        bound: true,
        disabled: false,
    };
    /** CP materializes canonical `action:` names in the frozen snapshot. */
    const prefixedCapAgent = {
        ...capAgent,
        permissionsSnapshot: [{ actionClass: "action:read", resource: "src/*" }],
    };
    const editCap = () =>
        wrapper!.get(`[data-testid="workspace-agent-edit-cap-${capAgent.principalId}"]`);
    const saveCap = () =>
        wrapper!.get(`[data-testid="workspace-agent-save-cap-${capAgent.principalId}"]`);

    let wrapper: Awaited<ReturnType<typeof mountOpenedPanel>> | null = null;

    afterEach(() => {
        wrapper?.unmount();
        wrapper = null;
    });

    it("keeps the edit entry disabled without MANAGE_WORKSPACE_AGENTS and fires no request", async () => {
        admin.value = false;
        apiMock.getWorkspaceAgents.mockResolvedValue([capAgent]);
        apiMock.getSelfPermissions.mockResolvedValue(USER_TIER_ONLY);
        wrapper = await mountOpenedPanel();

        expect(editCap().attributes("disabled")).toBeDefined();
        // 早退保护：即使通过 DOM 绕过禁用态触发 handler，也不能发请求或进入编辑态。
        await editCap().trigger("click");
        expect(
            wrapper
                .find(`[data-testid="workspace-agent-save-cap-${capAgent.principalId}"]`)
                .exists(),
        ).toBe(false);
        expect(apiMock.updateWorkspaceAgentCap).not.toHaveBeenCalled();
    });

    it("继承态：保存时省略 permissions（CP 记 capSource=baseline），且原子不可逐个改", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([capAgent]);
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        apiMock.updateWorkspaceAgentCap.mockResolvedValue({});
        wrapper = await mountOpenedPanel();

        await editCap().trigger("click");
        // 继承态下**没有**逐原子勾选框（不可逐个改），只有一句说明。
        await wrapper
            .get(`[data-testid="workspace-agent-cap-mode-inherit-${capAgent.principalId}"]`)
            .setValue();
        expect(wrapper.find(`[data-testid="agent-cap-write"]`).exists()).toBe(false);
        expect(
            wrapper
                .get(`[data-testid="workspace-agent-cap-inherit-hint-${capAgent.principalId}"]`)
                .text(),
        ).toContain(i18n.global.t("workspace.agentCapInheritHint"));

        await saveCap().trigger("click");
        await flushPromises();

        // 省略 = baseline：与「传 []」不是一回事（后者是显式零权限）。
        expect(apiMock.updateWorkspaceAgentCap).toHaveBeenCalledWith(
            WORKSPACE_ID,
            capAgent.principalId,
            undefined,
        );
    });

    it("显式零权限：一个都不勾直接保存 ⇒ 传 []（不是省略）", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([capAgent]);
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        apiMock.updateWorkspaceAgentCap.mockResolvedValue({});
        wrapper = await mountOpenedPanel();

        await editCap().trigger("click");
        // 显式态下勾选框在 DOM 里，且可以全部不勾。
        expect(wrapper.find(`[data-testid="agent-cap-write"]`).exists()).toBe(true);
        await saveCap().trigger("click");
        await flushPromises();

        expect(apiMock.updateWorkspaceAgentCap).toHaveBeenCalledWith(
            WORKSPACE_ID,
            capAgent.principalId,
            [],
        );
    });

    /**
     * One un-normalized read boundary caused four user-visible failures.
     * Each symptom is pinned by its own measured quantity so a partial fix cannot hide
     * behind the others.
     */
    async function mountPrefixedCapAgent() {
        apiMock.getWorkspaceAgents.mockResolvedValue([prefixedCapAgent]);
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        apiMock.updateWorkspaceAgentCap.mockResolvedValue({});
        return mountOpenedPanel();
    }

    async function openPrefixedCapEditor() {
        const mounted = await mountPrefixedCapAgent();
        await mounted
            .get(`[data-testid="workspace-agent-edit-cap-${prefixedCapAgent.principalId}"]`)
            .trigger("click");
        await flushPromises();
        return mounted;
    }

    it("renders the localized action label, not the canonical action:read string", async () => {
        const mounted = await mountPrefixedCapAgent();
        const row = expandedAgentRow(mounted, prefixedCapAgent.principalId);

        // 折叠态：只给摘要与展开入口，单条原子不上首屏。
        const collapsed = row.get('[data-testid="workspace-agent-cap"]');
        expect(collapsed.get('[data-testid="workspace-agent-cap-summary"]').text()).toBe(
            i18n.global.t("workspaceAgents.frozenCapSummary", { count: 1 }),
        );
        expect(collapsed.text()).not.toContain(i18n.global.t("workspace.agentActionRead"));
        expect(collapsed.text()).not.toContain("src/*");

        // 展开后逐条可见，且仍是可读词而不是 canonical action:read。
        await expandFrozenCap(mounted, prefixedCapAgent.principalId);
        const expanded = row.get('[data-testid="workspace-agent-cap"]');
        expect(expanded.text()).toContain(i18n.global.t("workspace.agentActionRead"));
        expect(expanded.text()).toContain("src/*");
        expect(expanded.text()).not.toContain("action:read");
    });

    it("checks the action checkbox from the canonical action:read snapshot", async () => {
        const mounted = await openPrefixedCapEditor();
        const box = mounted.get('[data-testid="agent-cap-read"]');
        expect((box.element as HTMLInputElement).checked).toBe(true);
    });

    it("shows the stored resource for the canonical action:read snapshot", async () => {
        const mounted = await openPrefixedCapEditor();
        expect(
            (mounted.get('[data-testid="agent-resource-read"]').element as HTMLInputElement).value,
        ).toBe("src/*");
    });

    it("does not duplicate the atom when toggling the canonical action:read snapshot", async () => {
        const mounted = await openPrefixedCapEditor();
        const box = mounted.get('[data-testid="agent-cap-read"]');
        await box.setValue(false);
        await box.setValue(true);
        await mounted
            .get(`[data-testid="workspace-agent-save-cap-${prefixedCapAgent.principalId}"]`)
            .trigger("click");
        await flushPromises();

        const saved = vi.mocked(api.updateWorkspaceAgentCap).mock.calls[0]?.[2] as
            | { actionClass: string; resource: string }[]
            | undefined;
        expect(saved?.filter((permission) => permission.actionClass === "read")).toHaveLength(1);
        expect(saved?.some((permission) => permission.actionClass === "action:read")).toBe(false);
    });

    it("filters cap: rows out of the action editor", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([
            {
                ...capAgent,
                permissionsSnapshot: [{ actionClass: "cap:workspace:admin", resource: "*" }],
            },
        ]);
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        apiMock.updateWorkspaceAgentCap.mockResolvedValue({});
        const mounted = await mountOpenedPanel();

        await mounted
            .get(`[data-testid="workspace-agent-edit-cap-${capAgent.principalId}"]`)
            .trigger("click");
        await flushPromises();
        await mounted
            .get(`[data-testid="workspace-agent-save-cap-${capAgent.principalId}"]`)
            .trigger("click");
        await flushPromises();

        expect(apiMock.updateWorkspaceAgentCap).toHaveBeenCalledWith(
            WORKSPACE_ID,
            capAgent.principalId,
            [],
        );
    });

    it("回显以 CP 的 capSource 为准：baseline 的主体打开即继承态", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([{ ...capAgent, capSource: "baseline" }]);
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        apiMock.updateWorkspaceAgentCap.mockResolvedValue({});
        wrapper = await mountOpenedPanel();

        await editCap().trigger("click");
        const inherit = wrapper.get(
            `[data-testid="workspace-agent-cap-mode-inherit-${capAgent.principalId}"]`,
        );
        expect((inherit.element as HTMLInputElement).checked).toBe(true);
        expect(wrapper.find(`[data-testid="agent-cap-write"]`).exists()).toBe(false);

        // 切回显式态才出现逐原子勾选框 —— 两态在 UI 上必须能互相到达。
        await wrapper
            .get(`[data-testid="workspace-agent-cap-mode-explicit-${capAgent.principalId}"]`)
            .setValue();
        expect(wrapper.find(`[data-testid="agent-cap-write"]`).exists()).toBe(true);
    });

    it("saves an edited cap after the projection grants MANAGE_WORKSPACE_AGENTS", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([capAgent]);
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        apiMock.updateWorkspaceAgentCap.mockResolvedValue({});
        wrapper = await mountOpenedPanel();

        await editCap().trigger("click");
        expect(
            saveCap().attributes("disabled"),
            "the save button follows the same capability gate",
        ).toBeUndefined();

        await wrapper.get(`[data-testid="agent-cap-write"]`).setValue(true);
        await wrapper.get(`[data-testid="agent-resource-write"]`).setValue("src/*");
        await saveCap().trigger("click");
        await flushPromises();

        expect(apiMock.updateWorkspaceAgentCap).toHaveBeenCalledWith(
            WORKSPACE_ID,
            capAgent.principalId,
            [{ actionClass: "write", resource: "src/*" }],
        );
        expect(wrapper.get('[role="status"]').text()).toContain(
            i18n.global.t("workspace.agentCapSaved"),
        );
    });

    it("blocks an explicit cap that exceeds the operator's own atoms before submitting", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([capAgent]);
        // 操作者只有管理原子：勾 write 就是「授出自己没有的原子」。
        apiMock.getSelfPermissions.mockResolvedValue({
            ...WORKSPACE_ONLY,
            workspaces: [
                {
                    ...WORKSPACE_ONLY.workspaces[0],
                    permissions: [
                        { actionClass: "MANAGE_WORKSPACE_AGENTS", resource: WORKSPACE_ID },
                    ],
                },
            ],
        });
        apiMock.updateWorkspaceAgentCap.mockResolvedValue({});
        wrapper = await mountOpenedPanel();

        await editCap().trigger("click");
        await wrapper.get(`[data-testid="agent-cap-write"]`).setValue(true);
        await flushPromises();

        expect(
            wrapper
                .find(`[data-testid="workspace-agent-cap-exceeds-${capAgent.principalId}"]`)
                .exists(),
            "越权勾选必须即时提示，而不是等服务端 403",
        ).toBe(true);
        expect(saveCap().attributes("disabled")).toBeDefined();
        expect(apiMock.updateWorkspaceAgentCap).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("maps 403 AGENT_PERMISSION_SCOPE_EXCEEDED to localized copy + code, not raw detail", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([capAgent]);
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        apiMock.updateWorkspaceAgentCap.mockRejectedValue(
            new ApiError({
                status: 403,
                code: "AGENT_PERMISSION_SCOPE_EXCEEDED",
                detail: "Workspace cap exceeds held permissions: principal-exceeding=[write@*] actor-exceeding=[write@src/*]",
                requestId: "test-request",
            }),
        );
        wrapper = await mountOpenedPanel();

        await editCap().trigger("click");
        await saveCap().trigger("click");
        await flushPromises();

        const text = wrapper.find('[data-testid="agent-error"]').text();
        expect(text).toContain(i18n.global.t("workspace.agentSaveFailed"));
        expect(text).toContain("（AGENT_PERMISSION_SCOPE_EXCEEDED）");
        expect(text).not.toContain("principal-exceeding=");
    });

    it("maps a plain FORBIDDEN to the localized actionable hint, never the raw detail", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([capAgent]);
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        const ErrorCtor = ApiError as unknown as new (code: string) => Error;
        apiMock.updateWorkspaceAgentCap.mockRejectedValue(new ErrorCtor("FORBIDDEN"));
        wrapper = await mountOpenedPanel();

        await editCap().trigger("click");
        await saveCap().trigger("click");
        await flushPromises();

        const text = wrapper.find('[data-testid="agent-error"]').text();
        expect(text).toContain(i18n.global.t("workspace.agentBindForbidden"));
        expect(text).not.toContain("CREATE_ACCOUNT permission is required");
    });

    it("shows localized copy + code for ROLE_BINDING_EXCEEDS_CAP, not the CP detail", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([capAgent]);
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        apiMock.updateWorkspaceAgentCap.mockRejectedValue(
            new ApiError({
                status: 403,
                code: "ROLE_BINDING_EXCEEDS_CAP",
                detail: "principal-exceeding=[write@*] actor-exceeding=[]",
                requestId: "test-request",
            }),
        );
        wrapper = await mountOpenedPanel();

        await editCap().trigger("click");
        await saveCap().trigger("click");
        await flushPromises();

        const text = wrapper.find('[data-testid="agent-error"]').text();
        expect(text).toContain(i18n.global.t("workspace.agentSaveFailed"));
        expect(text).toContain("（ROLE_BINDING_EXCEEDS_CAP）");
        expect(text).not.toContain("principal-exceeding=");
    });
});

// 未绑定的行要显式标「未绑定」，否则用户以为它已经能用。
describe("WorkspaceAgentsPanel unbound badge", () => {
    it("marks a row without a workspace binding", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([
            {
                principalId: "cccccccc-3333-4333-8333-cccccccccccc",
                name: "Not bound yet",
                templateId: null,
                templateName: null,
                createdAt: "2026-11-02T00:00:00Z",
                permissionsSnapshot: [],
                bound: false,
                disabled: false,
            },
            {
                principalId: "dddddddd-4444-4444-8444-dddddddddddd",
                name: "Bound already",
                templateId: null,
                templateName: null,
                createdAt: "2026-11-02T00:00:00Z",
                permissionsSnapshot: [],
                bound: true,
                disabled: false,
            },
        ]);
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        const wrapper = await mountOpenedPanel();

        const unboundBadge = wrapper.find(
            '[data-testid="agent-unbound-badge-cccccccc-3333-4333-8333-cccccccccccc"]',
        );
        expect(unboundBadge.exists(), "an unbound row must say so").toBe(true);
        expect(unboundBadge.text()).toMatch(/未绑定|Not bound/i);
        expect(
            wrapper
                .find('[data-testid="agent-unbound-badge-dddddddd-4444-4444-8444-dddddddddddd"]')
                .exists(),
            "a bound row must not carry the unbound badge",
        ).toBe(false);
        wrapper.unmount();
    });
});

// 冻结快照/生效上限里的 canonical 原子名不得裸显到中文界面。
describe("WorkspaceAgentsPanel atom display localization", () => {
    const RAW_FORMS = ["action:", "cap:", "MANAGE_", "credential_use"];
    const localizedRow = {
        principalId: "aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa",
        name: "Localized atoms",
        templateId: null,
        templateName: null,
        createdAt: "2026-11-02T00:00:00Z",
        permissionsSnapshot: [
            { actionClass: "action:read", resource: "*" },
            { actionClass: "action:credential_use", resource: "*" },
            { actionClass: "cap:workspace:admin", resource: "*" },
            { actionClass: "MANAGE_WORKSPACE_MCP", resource: "*" },
            { actionClass: "UNREGISTERED_ATOM_X", resource: "*" },
        ],
        bound: true,
        disabled: false,
    };

    it("renders readable words for action:/cap:/uppercase atoms and never the raw spelling", async () => {
        apiMock.getWorkspaceAgents.mockResolvedValue([localizedRow]);
        apiMock.getSelfPermissions.mockResolvedValue(WORKSPACE_ONLY);
        const wrapper = await mountOpenedPanel();

        const row = expandedAgentRow(wrapper, localizedRow.principalId);
        const collapsed = row.get('[data-testid="workspace-agent-cap"]');
        // 折叠态：五条原子都不上首屏，只留摘要；raw 拼写同样不可见。
        expect(collapsed.get('[data-testid="workspace-agent-cap-summary"]').text()).toBe(
            i18n.global.t("workspaceAgents.frozenCapSummary", { count: 5 }),
        );
        expect(collapsed.text()).not.toContain(i18n.global.t("workspace.agentActionRead"));
        for (const raw of RAW_FORMS) {
            expect(collapsed.text(), `collapsed snapshot must not show ${raw}`).not.toContain(raw);
        }
        expect(collapsed.text()).not.toContain("UNREGISTERED_ATOM_X");

        await expandFrozenCap(wrapper, localizedRow.principalId);
        const cap = row.get('[data-testid="workspace-agent-cap"]').text();

        expect(cap).toContain(i18n.global.t("workspace.agentActionRead"));
        expect(cap).toContain(i18n.global.t("workspace.agentActionCredentialUse"));
        expect(cap).toContain(i18n.global.t("workspace.agentAtomCapWorkspaceAdmin"));
        expect(cap).toContain(i18n.global.t("workspace.agentAtomManageWorkspaceMcp"));
        // 未登记的原子收敛成「其他权限」，而不是把 canonical 拼写丢给用户。
        expect(cap).toContain(i18n.global.t("workspace.agentAtomOther"));
        for (const raw of RAW_FORMS) {
            expect(cap, `frozen snapshot must not show raw atom form ${raw}`).not.toContain(raw);
        }
        expect(cap).not.toContain("UNREGISTERED_ATOM_X");
        wrapper.unmount();
    });
});

// ── 只读「记忆」区（四态 + 404 不当崩溃 + 无写入控件） ────────────────
