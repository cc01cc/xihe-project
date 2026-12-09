import { createPinia, setActivePinia } from "pinia";
import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type * as vueRouterModule from "vue-router";
import type * as apiModule from "../../../composables/api";
import type * as workspaceContextModule from "../../../lib/workspaceContext";
import ResourceDetailView from "../ResourceDetailView.vue";
import { i18n } from "../../../i18n";
import { useAuditStore } from "../../../stores/audit";

/**
 * task-228：详情页**四态 + 数据接线**（组件级）。
 *
 * <p>判据纪律：每条状态都断言"看得见的那句话的键 + 关键 DOM"，而不是只断言"没崩"；
 * 未接线态必须**不调**该资源没有的读面（用 mock 调用次数当负数判据）。</p>
 *
 * <p>task-254：凭据的 USER/WORKSPACE 读面改走 `useCredentialsStore().load()`（"缺工作区上下文
 * 就不请求"的守卫只有 `store.load` 一处），所以本 spec 需要 active Pinia；`api` 仍走本文件的
 * `vi.mock("../../../composables/api")`，store 也从同一路径 import ⇒ mock 对 store 同样生效。</p>
 */
const {
    apiMock,
    instanceMock,
    routeMock,
    routerMock,
    workspaceMock,
    pushMock,
    backMock,
    adminMock,
} = vi.hoisted(() => ({
    apiMock: {
        listCredentials: vi.fn<(params: unknown) => Promise<unknown>>(),
        getCredentialReferences: vi.fn<(id: string) => Promise<unknown>>(),
        getCredentialEvents: vi.fn<(id: string) => Promise<unknown>>(),
        getWorkspaceSkills: vi.fn<(id: string) => Promise<unknown>>(),
        getSkillDefinition: vi.fn<(id: string, body?: boolean) => Promise<unknown>>(),
        listMyAgentPrincipals: vi.fn<() => Promise<unknown>>(),
        getWorkspaceAgents: vi.fn<(id: string) => Promise<unknown>>(),
        getAgentRoles: vi.fn<(ws: string, pid: string) => Promise<unknown>>(),
        getAgentSkills: vi.fn<(ws: string, pid: string) => Promise<unknown>>(),
        getStdioServers: vi.fn<(ws: string) => Promise<unknown>>(),
        getMcpServerStatus: vi.fn<(ws: string) => Promise<unknown>>(),
        getHealth: vi.fn<() => Promise<unknown>>(),
        listAuditEntries: vi.fn<(filters: unknown) => Promise<unknown>>(),
    },
    instanceMock: {
        listInstanceCredentials: vi.fn<() => Promise<unknown>>(),
        listInstanceAgents: vi.fn<() => Promise<unknown>>(),
        listInstanceMcpServers: vi.fn<() => Promise<unknown>>(),
    },
    routeMock: {
        meta: { resourceId: "credentials" } as Record<string, unknown>,
        query: {} as Record<string, unknown>,
        params: { pk: "cred-1" } as Record<string, unknown>,
        fullPath: "/resources/credentials/cred-1?layer=USER",
    },
    routerMock: {} as {
        push: unknown;
        back: unknown;
        options: { history: { state: { back: unknown } } };
    },
    workspaceMock: { readTabWorkspaceId: vi.fn<() => string | null>() },
    pushMock: vi.fn<(location: unknown) => Promise<void>>(),
    backMock: vi.fn<() => void>(),
    adminMock: { hasInstanceAdminCapability: false },
}));

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return { ...actual, api: apiMock };
});
vi.mock("../../../services/instanceResources", () => instanceMock);
vi.mock("../../../lib/logger", () => ({
    logger: { error: vi.fn<(message: string) => void>(), warn: vi.fn<(message: string) => void>() },
}));
vi.mock("../../../lib/workspaceContext", async (importOriginal) => {
    const actual = await importOriginal<typeof workspaceContextModule>();
    return {
        ...actual,
        readTabWorkspaceId: workspaceMock.readTabWorkspaceId,
    };
});
vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({ hasInstanceAdminCapability: adminMock.hasInstanceAdminCapability }),
}));
/**
 * task-2183：MCP 审计区块经 `useAuditStore` 读面；这里只替身 store，
 * 让「非 MCP 不请求」与「MCP 默认 scope」两条断言都不打到真实 API。
 */
vi.mock("../../../stores/audit", async (importOriginal) => {
    const actual = await importOriginal<typeof import("../../../stores/audit")>();
    return {
        ...actual,
        useAuditStore: () => {
            const store = actual.useAuditStore();
            return {
                ...store,
                load: vi.fn<(filters: unknown, types?: unknown) => Promise<void>>(
                    async (filters) => {
                        apiMock.listAuditEntries(filters);
                    },
                ),
            };
        },
    };
});
vi.mock("vue-router", async (importOriginal) => {
    const actual = await importOriginal<typeof vueRouterModule>();
    return {
        ...actual,
        useRoute: () => routeMock,
        useRouter: () => routerMock,
    };
});
// 用**真 locale** 而不是键回显：仓库的挂载兜底断言会抓"渲染出裸 i18n 键"
// （`src/test-utils/i18nKeys.ts`），键回显会让新 spec 进欠账台账 —— 那是把债当交付。

routerMock.push = pushMock;
routerMock.back = backMock;
routerMock.options = { history: { state: { back: null as unknown } } };

function mountView() {
    return mount(ResourceDetailView, {
        global: {
            plugins: [i18n],
            stubs: {
                RouterLink: { template: "<a><slot /></a>" },
                Button: { template: "<button><slot /></button>" },
            },
        },
    });
}

function setRoute(input: {
    resourceId: string;
    layer?: string;
    pk: string;
    workspace?: string | null;
}) {
    routeMock.meta = { resourceId: input.resourceId };
    routeMock.query = input.layer ? { layer: input.layer } : {};
    routeMock.params = { pk: input.pk };
    routeMock.fullPath = `/resources/${input.resourceId}/${input.pk}?layer=${input.layer ?? ""}`;
    workspaceMock.readTabWorkspaceId.mockReturnValue(input.workspace ?? null);
}

const credentialRow = {
    id: "cred-1",
    label: "部署令牌",
    kind: "token",
    deliveryTier: "reveal",
    ownerType: "USER",
    ownerId: "mock-user",
    status: "active",
    fingerprint: "fp:abcd",
    revision: 2,
    createdAt: "2026-11-01T00:00:00Z",
    replacedAt: null,
    referenceCount: 1,
};

beforeEach(() => {
    vi.clearAllMocks();
    adminMock.hasInstanceAdminCapability = false;
    // task-254：凭据读面走 store ⇒ 每个用例都要一个新的 active Pinia（store 是单例，跨用例复用
    // 会把上一个用例的 `credentials`/`error`/`scopeMissing` 带进来）。
    setActivePinia(createPinia());
    routeMock.meta = { resourceId: "credentials" };
    routeMock.query = {};
    routeMock.params = { pk: "cred-1" };
    routeMock.fullPath = "/resources/credentials/cred-1?layer=USER";
    routerMock.options = { history: { state: { back: null as unknown } } };
    workspaceMock.readTabWorkspaceId.mockReturnValue(null);
});

describe("ResourceDetailView — 凭据（USER/WORKSPACE/INSTANCE）", () => {
    it("四态之「正常」：元数据 + 引用 + 审计事件都来自已接线读面", async () => {
        setRoute({ resourceId: "credentials", layer: "USER", pk: "cred-1" });
        apiMock.listCredentials.mockResolvedValue({ credentials: [credentialRow], count: 1 });
        apiMock.getCredentialReferences.mockResolvedValue({
            references: [
                {
                    source: "grant",
                    subjectType: "agent",
                    subjectId: "principal-1",
                    actionClass: "credential_use",
                    resource: "*",
                },
            ],
        });
        apiMock.getCredentialEvents.mockResolvedValue({
            events: [
                {
                    id: "ev-1",
                    eventType: "REVEALED",
                    actor: "mock-user",
                    createdAt: "2026-11-02T00:00:00Z",
                },
            ],
        });

        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.get('[data-testid="resource-detail-title"]').text()).toBe("部署令牌");
        expect(wrapper.get('[data-testid="resource-detail-layer"]').text()).toBe("我的凭据");
        expect(wrapper.get('[data-testid="resource-detail-fields"]').text()).toContain("指纹");
        // 引用与审计是两条独立读面，各自的区块都要出现。
        expect(wrapper.get('[data-testid="resource-detail-section-references"]').text()).toContain(
            "principal-1",
        );
        expect(wrapper.get('[data-testid="resource-detail-section-events"]').text()).toContain(
            "REVEALED",
        );
        // task-254：读面改走 `store.load("USER", undefined)` ⇒ 调用参数不再带显式
        // `ownerId: undefined`（store 只在有值时才展开）。**HTTP wire 没变**：`ownerId` 无论
        // 显式 undefined 还是缺键，axios 都不发这个参数 ⇒ 仍是 `?ownerType=USER`。
        expect(apiMock.listCredentials).toHaveBeenCalledWith({ ownerType: "USER" });
        expect(apiMock.listCredentials.mock.calls[0]?.[0]).not.toHaveProperty("ownerId");
    });

    it("四态之「404」：读面成功但 pk 不在该层 ⇒ not-found（不是未接线、不是错误）", async () => {
        setRoute({ resourceId: "credentials", layer: "USER", pk: "gone" });
        apiMock.listCredentials.mockResolvedValue({ credentials: [credentialRow], count: 1 });

        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="resource-detail-not-found"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="resource-detail-not-found"]').text()).toContain(
            "找不到这条资源",
        );
        // 404 态不该继续打引用/审计读面（省两发无意义请求）。
        expect(apiMock.getCredentialReferences).not.toHaveBeenCalled();
    });

    it("实例层走 /instance/credentials，且**如实写明**没有引用/审计读面", async () => {
        setRoute({ resourceId: "credentials", layer: "INSTANCE", pk: "ic-1" });
        instanceMock.listInstanceCredentials.mockResolvedValue({
            credentials: [
                {
                    id: "ic-1",
                    label: "平台令牌",
                    kind: "token",
                    deliveryTier: "lease",
                    status: "active",
                    fingerprint: "fp:inst",
                    revision: 1,
                    createdAt: null,
                    replacedAt: null,
                    referenceCount: 0,
                },
            ],
        });

        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.get('[data-testid="resource-detail-body"]').text()).toContain("平台令牌");
        // task-70：task-57（`b1466c698`，D-1879）把这句里「读面/契约」的行话去掉了，**语义没变**：
        // 实例层凭据的两块数据（谁在引用、审计记录）都不存在，所以两个区块不渲染 —— 但「不渲染」
        // 不等于「没有引用」，这句必须留着，否则用户会把「没展示」读成「没人用」。
        // 所以这里钉**语义三件**而不是旧长句，措辞可改、承诺不可丢。
        const note = wrapper.get('[data-testid="resource-detail-note"]').text();
        expect(note).toContain("实例层凭据");
        expect(note).toContain("谁在引用它");
        expect(note).toContain("审计记录");
        expect(note, "「没展示」不许被读成「没有引用」").toContain("这不等于");
        expect(apiMock.listCredentials).not.toHaveBeenCalled();
        expect(apiMock.getCredentialReferences).not.toHaveBeenCalled();
        // task-254：实例层分支一行未动 —— 仍然只打 `/instance/credentials` 那一条读面。
        expect(instanceMock.listInstanceCredentials).toHaveBeenCalledTimes(1);
    });
});

describe("ResourceDetailView — task-254：WORKSPACE 缺上下文就不请求（复用 store 守卫）", () => {
    it("无 workspaceId ⇒ 一个列表请求都不发，走既有 unwired 诚实块（不是「0 条」）", async () => {
        setRoute({
            resourceId: "credentials",
            layer: "WORKSPACE",
            pk: "ws-cred-1",
            workspace: null,
        });
        const wrapper = mountView();
        await flushPromises();

        // ④ 失败面「发了不该发的请求」：缺 ownerId 的 WORKSPACE 列表请求在 CP 侧恒 403，
        // 静默退化成无参更坏（会把工作区凭据读成个人凭据）。
        expect(apiMock.listCredentials).not.toHaveBeenCalled();
        expect(apiMock.getCredentialReferences).not.toHaveBeenCalled();
        expect(apiMock.getCredentialEvents).not.toHaveBeenCalled();
        // 诚实块：复用 detail 页既有的 unwired 形态与既有 i18n 键（不新增 testid / 文案）。
        expect(wrapper.get('[data-testid="resource-detail-unwired"]').text()).toContain(
            "没有工作区上下文",
        );
        // ⑤ 失败面「把未知读成没有」：不渲染任何"0 条"叙述，也不渲染引用区块的空态句。
        expect(wrapper.text()).not.toContain("0 条");
        expect(wrapper.find('[data-testid="resource-detail-section-references"]').exists()).toBe(
            false,
        );
        // ⑥ 失败面「假装有数据」：phase !== ready 时不得渲染 ready 壳（标题/字段/正文）。
        expect(wrapper.find('[data-testid="resource-detail-body"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="resource-detail-title"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="resource-detail-fields"]').exists()).toBe(false);
    });

    it("有 workspaceId ⇒ 仍发双参（ownerId 真的在参数里）并进入 ready", async () => {
        setRoute({
            resourceId: "credentials",
            layer: "WORKSPACE",
            pk: "ws-cred-1",
            workspace: "ws-1",
        });
        apiMock.listCredentials.mockResolvedValue({
            credentials: [
                { ...credentialRow, id: "ws-cred-1", ownerType: "WORKSPACE", ownerId: "ws-1" },
            ],
            count: 1,
        });
        apiMock.getCredentialReferences.mockResolvedValue({ references: [] });
        apiMock.getCredentialEvents.mockResolvedValue({ events: [] });

        const wrapper = mountView();
        await flushPromises();

        const call = apiMock.listCredentials.mock.calls[0]?.[0] as {
            ownerType?: string;
            ownerId?: string;
        };
        expect(call.ownerType).toBe("WORKSPACE");
        // 「URL 含 ownerId」的组件级等价断言：参数里带了工作区 id（axios 会把它发成 `?ownerId=`）。
        expect(call.ownerId).toBe("ws-1");
        expect(wrapper.get('[data-testid="resource-detail-title"]').text()).toBe("部署令牌");
        expect(wrapper.find('[data-testid="resource-detail-unwired"]').exists()).toBe(false);
        expect(apiMock.getCredentialReferences).toHaveBeenCalledWith("ws-cred-1");
    });
});

describe("ResourceDetailView — 技能/知识库（未接线诚实态）", () => {
    it("技能个人层走单条定义读面（T2b.3：不再是未接线态）", async () => {
        setRoute({ resourceId: "skills", layer: "USER", pk: "skill-1" });
        apiMock.getSkillDefinition.mockResolvedValue({
            skillId: "skill-1",
            name: "我的私有技能",
            definitionScope: { type: "user", workspaceId: null },
            description: "只属于我",
            bodyTokensEst: 12,
            oversize: false,
            trusted: false,
            sourcePath: "skills/mine/SKILL.md",
            contentHash: "hash-mine",
            version: 1,
            attachments: [],
            updatedAt: "2026-11-12T00:00:00Z",
            body: "# 私有\n\n只有我能读…",
        });
        const wrapper = mountView();
        await flushPromises();

        // 个人层用**同一张**单条读面（CP 只返回调用者自己的行，`openapi.yaml:5465`）⇒
        // 既不是"未接线"，也不需要 `getWorkspaceSkills`（那是工作区层的事）。
        expect(apiMock.getSkillDefinition).toHaveBeenCalledWith("skill-1", true);
        expect(apiMock.getWorkspaceSkills).not.toHaveBeenCalled();
        expect(wrapper.find('[data-testid="resource-detail-unwired"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="resource-detail-title"]').text()).toBe("我的私有技能");
        expect(wrapper.get('[data-testid="resource-detail-layer"]').text()).toBe("我的技能");
    });

    it("技能个人层读不到（404）⇒ not-found，而不是未接线", async () => {
        setRoute({ resourceId: "skills", layer: "USER", pk: "missing" });
        apiMock.getSkillDefinition.mockResolvedValue(null);
        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="resource-detail-not-found"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="resource-detail-unwired"]').exists()).toBe(false);
    });

    it("技能实例层走单条定义读面（含正文）", async () => {
        setRoute({ resourceId: "skills", layer: "INSTANCE", pk: "skill-1" });
        apiMock.getSkillDefinition.mockResolvedValue({
            skillId: "skill-1",
            name: "部署技能",
            definitionScope: { type: "instance", workspaceId: null },
            description: "一键部署",
            bodyTokensEst: 42,
            oversize: false,
            trusted: true,
            sourcePath: "skills/deploy/SKILL.md",
            contentHash: "hash-1",
            version: 3,
            attachments: [],
            updatedAt: "2026-11-03T00:00:00Z",
            body: "# 部署\n\n步骤…",
        });

        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.get('[data-testid="resource-detail-title"]').text()).toBe("部署技能");
        expect(wrapper.get('[data-testid="resource-detail-block"]').text()).toContain("步骤");
        expect(apiMock.getSkillDefinition).toHaveBeenCalledWith("skill-1", true);
        expect(apiMock.getSkillDefinition).toHaveBeenCalledTimes(1);
    });

    it("工作区层缺工作区上下文 ⇒ 未接线（说明是「没有上下文」，不是产品缺口）", async () => {
        // task-145 / DSD-1511：skills / mcp 的 WORKSPACE 层已迁到「工作区设置」，资源区里**只剩
        // credentials 还有 WORKSPACE 层** ⇒ 「缺工作区上下文」这条语义现在由它承载（技能/技能页
        // 的 WORKSPACE 深链会被 resolveResourceLayer 归一成 USER，不再进无上下文分支）。
        setRoute({ resourceId: "credentials", layer: "WORKSPACE", pk: "cred-1" });
        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.get('[data-testid="resource-detail-unwired"]').text()).toContain(
            "没有工作区上下文",
        );
        // 缺上下文 ⇒ 一个数据请求都不发（守卫只在 store.load 一处，本页只消费裁决）。
        expect(apiMock.listCredentials).not.toHaveBeenCalled();
        expect(apiMock.getWorkspaceSkills).not.toHaveBeenCalled();
    });

    it("知识库（0 层 + G3）⇒ 不放行详情，一个字的数据请求都不发", async () => {
        setRoute({ resourceId: "knowledge", layer: "WORKSPACE", pk: "kb-1" });
        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.get('[data-testid="resource-detail-unwired"]').text()).toContain(
            "知识库没有实体",
        );
        expect(apiMock.listCredentials).not.toHaveBeenCalled();
        expect(apiMock.getWorkspaceSkills).not.toHaveBeenCalled();
        expect(apiMock.listMyAgentPrincipals).not.toHaveBeenCalled();
    });
});

// task-96：智能体详情（三层）随资源区摘除一并删除 —— 该资源不再有详情页，
// 旧 URL 在 `router/index.ts` 里 302 到新落点（判据在 `router/__tests__/agentLandingRoutes.spec.ts`）。
describe("ResourceDetailView — MCP（全平台层；本工作区层已迁）", () => {
    beforeEach(() => {
        adminMock.hasInstanceAdminCapability = true;
    });

    /**
     * task-145 / DSD-1511：mcp 的 WORKSPACE 层已迁到「工作区设置」，资源区里只剩 INSTANCE
     * ⇒ 深链 `?layer=WORKSPACE` 会被 `resolveResourceLayer` 归一成 INSTANCE（同批判据见
     * `router/__tests__/resourceDetailRoutes.spec.ts` 的两条回落断言）。
     *
     * <p>所以这两条用例从「工作区层两个读面」改为「全平台层一条读面」，并用**负断言**钉住
     * 迁移的后果：`getStdioServers` / `getMcpServerStatus` 不再被这一页调用。</p>
     */
    it("MCP 全平台层：读面来自 listInstanceMcpServers，按 id 或 name 命中", async () => {
        setRoute({ resourceId: "mcp", layer: "INSTANCE", pk: "fs-server" });
        instanceMock.listInstanceMcpServers.mockResolvedValue({
            servers: [
                {
                    id: "srv-1",
                    name: "fs-server",
                    transport: "stdio",
                    url: null,
                    enabled: true,
                    credentialId: null,
                    createdAt: "2026-11-01T00:00:00Z",
                    states: {
                        name: "value",
                        transport: "value",
                        url: "empty",
                        enabled: "value",
                        credentialId: "empty",
                        createdAt: "value",
                    },
                },
            ],
            count: 1,
        });

        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.get('[data-testid="resource-detail-title"]').text()).toBe("fs-server");
        expect(wrapper.get('[data-testid="resource-detail-layer"]').text()).toBe("全平台 MCP");
        expect(wrapper.get('[data-testid="resource-detail-field-transport"]').text()).toContain(
            "stdio",
        );
        // 反证：本工作区读面（stdio-servers / mcp status）不再被这一页调用。
        expect(apiMock.getStdioServers).not.toHaveBeenCalled();
        expect(apiMock.getMcpServerStatus).not.toHaveBeenCalled();
    });

    it("task-2183：MCP 详情渲染审计区块，默认 type=mcp_invocation + 当前 workspace", async () => {
        setRoute({
            resourceId: "mcp",
            layer: "INSTANCE",
            pk: "fs-server",
            workspace: "workspace-1",
        });
        instanceMock.listInstanceMcpServers.mockResolvedValue({
            servers: [
                {
                    id: "srv-1",
                    name: "fs-server",
                    transport: "stdio",
                    url: null,
                    enabled: true,
                    credentialId: null,
                    createdAt: "2026-11-01T00:00:00Z",
                    states: {
                        name: "value",
                        transport: "value",
                        url: "empty",
                        enabled: "value",
                        credentialId: "empty",
                        createdAt: "value",
                    },
                },
            ],
            count: 1,
        });
        apiMock.listAuditEntries.mockResolvedValue({
            entries: [],
            page: 0,
            size: 20,
            totalElements: 0,
            totalPages: 0,
        });

        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="mcp-audit-panel"]').exists()).toBe(true);
        expect(apiMock.listAuditEntries).toHaveBeenCalledWith(
            expect.objectContaining({
                type: "mcp_invocation",
                workspaceId: "workspace-1",
            }),
        );
    });

    it("task-2183：非 MCP 资源详情不渲染审计区块，也不请求审计读面", async () => {
        setRoute({ resourceId: "credentials", layer: "INSTANCE", pk: "ic-1" });
        instanceMock.listInstanceCredentials.mockResolvedValue({
            credentials: [
                {
                    id: "ic-1",
                    label: "实例令牌",
                    kind: "token",
                    deliveryTier: "reveal",
                    status: "active",
                    fingerprint: "fp",
                    revision: 1,
                    createdAt: null,
                    replacedAt: null,
                    referenceCount: 0,
                    states: {},
                },
            ],
            count: 1,
        });

        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="resource-detail-body"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="mcp-audit-panel"]').exists()).toBe(false);
        expect(apiMock.listAuditEntries).not.toHaveBeenCalled();
    });

    it("MCP 全平台层没有该 pk ⇒ 404（读面成功但不在该层）", async () => {
        setRoute({ resourceId: "mcp", layer: "INSTANCE", pk: "missing" });
        instanceMock.listInstanceMcpServers.mockResolvedValue({ servers: [], count: 0 });

        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="resource-detail-not-found"]').exists()).toBe(true);
    });
});

describe("ResourceDetailView — 错误态与返回栈", () => {
    it("读面失败 ⇒ 错误态 + getHealth 诊断（区分后端不健康与单条读不到）", async () => {
        setRoute({ resourceId: "credentials", layer: "USER", pk: "cred-1" });
        apiMock.listCredentials.mockRejectedValue(new Error("boom"));
        apiMock.getHealth.mockResolvedValue({ status: "DOWN" });

        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.get('[data-testid="resource-detail-error"]').text()).toContain(
            "读取详情失败",
        );
        expect(wrapper.get('[data-testid="resource-detail-error-message"]').text()).toBe("boom");
        expect(wrapper.get('[data-testid="resource-detail-health"]').text()).toContain("DOWN");
        expect(apiMock.getHealth).toHaveBeenCalledTimes(1);
    });

    it("无应用内历史 ⇒ 返回列表（回落到当前层）", async () => {
        // 回落到「当前层」的判据要看**真的还存在的层**：skills 的 WORKSPACE 已迁（DSD-1511）⇒
        // 用 credentials 的 WORKSPACE 层承载这条语义。
        setRoute({
            resourceId: "credentials",
            layer: "WORKSPACE",
            pk: "cred-1",
            workspace: "ws-1",
        });
        apiMock.listCredentials.mockResolvedValue({ credentials: [credentialRow], count: 1 });
        apiMock.getCredentialReferences.mockResolvedValue({ references: [] });
        apiMock.getCredentialEvents.mockResolvedValue({ events: [] });
        const wrapper = mountView();
        await flushPromises();

        await wrapper.get('[data-testid="resource-detail-back"]').trigger("click");
        expect(backMock).not.toHaveBeenCalled();
        expect(pushMock).toHaveBeenCalledWith("/resources/credentials?layer=WORKSPACE");
    });

    it("有应用内历史 ⇒ 后退优先（不 push 列表页）", async () => {
        setRoute({
            resourceId: "credentials",
            layer: "WORKSPACE",
            pk: "cred-1",
            workspace: "ws-1",
        });
        routerMock.options = {
            history: { state: { back: "/resources/credentials?layer=WORKSPACE" } },
        };
        apiMock.listCredentials.mockResolvedValue({ credentials: [credentialRow], count: 1 });
        apiMock.getCredentialReferences.mockResolvedValue({ references: [] });
        apiMock.getCredentialEvents.mockResolvedValue({ events: [] });
        const wrapper = mountView();
        await flushPromises();

        await wrapper.get('[data-testid="resource-detail-back"]').trigger("click");
        expect(backMock).toHaveBeenCalledTimes(1);
        expect(pushMock).not.toHaveBeenCalled();
    });
});

/**
 * task-42：**三态**在页面上的可读差异 + 冻结期的负断言。
 *
 * <p>为什么要在组件层再钉一次：`detailFieldStates.spec.ts` 钉的是装配逻辑（纯函数），
 * 但「用户到底看到什么」取决于模板 —— 装配对了、模板把 `empty` 也当 `value` 画成空串，
 * 页面依旧长得一样。所以这一组断言 `data-field-state` 与可见文本两头。</p>
 *
 * <p>`data-field-state` 是给机器读的那一路（与 `task-296` 来源列冻结的三路信号同源：
 * 列头文案 / 取值单元格 / 结构化 testid）；只断文本会漏掉「文本恰好相同」的情形。</p>
 */
describe("ResourceDetailView — 字段三态（task-42）", () => {
    it("键在但空 ⇒ 画「（空）」；键不在 ⇒ 进「接口未返回」清单（两者不再都消失）", async () => {
        setRoute({ resourceId: "credentials", layer: "USER", pk: "cred-1" });
        const row: Record<string, unknown> = { ...credentialRow, fingerprint: "" };
        delete row.replacedAt;
        apiMock.listCredentials.mockResolvedValue({ credentials: [row], count: 1 });
        apiMock.getCredentialReferences.mockResolvedValue({ references: [] });
        apiMock.getCredentialEvents.mockResolvedValue({ events: [] });

        const wrapper = mountView();
        await flushPromises();

        // 数据问题：键在、值为空 ⇒ 一行显式的「（空）」
        const fingerprint = wrapper.get('[data-testid="resource-detail-field-fingerprint"]');
        expect(fingerprint.attributes("data-field-state")).toBe("empty");
        expect(fingerprint.text()).toBe("（空）");

        // 契约问题：键不在 ⇒ 不画数据行，在清单里点名
        expect(wrapper.find('[data-testid="resource-detail-field-replacedAt"]').exists()).toBe(
            false,
        );
        const absent = wrapper
            .get('[data-testid="resource-detail-absent-fields"]')
            .findAll('[data-testid="resource-detail-absent-field"]');
        expect(absent.map((node) => node.text())).toContain("替换时间");
    });

    it("阳性对照：同一个 replacedAt 键给了值 ⇒ 画数据行且不进缺席清单", async () => {
        setRoute({ resourceId: "credentials", layer: "USER", pk: "cred-1" });
        apiMock.listCredentials.mockResolvedValue({
            credentials: [
                { ...credentialRow, fingerprint: "fp:abcd", replacedAt: "2026-11-01T00:00:00Z" },
            ],
            count: 1,
        });
        apiMock.getCredentialReferences.mockResolvedValue({ references: [] });
        apiMock.getCredentialEvents.mockResolvedValue({ events: [] });

        const wrapper = mountView();
        await flushPromises();

        const replaced = wrapper.get('[data-testid="resource-detail-field-replacedAt"]');
        expect(replaced.attributes("data-field-state")).toBe("value");
        expect(replaced.text()).toContain("2026-11-01");
        expect(wrapper.find('[data-testid="resource-detail-absent-fields"]').exists()).toBe(false);
    });

    it("来源列仍不渲染（task-296 冻结期：只加负断言，不改列）", async () => {
        setRoute({ resourceId: "credentials", layer: "USER", pk: "cred-1" });
        apiMock.listCredentials.mockResolvedValue({ credentials: [credentialRow], count: 1 });
        apiMock.getCredentialReferences.mockResolvedValue({ references: [] });
        apiMock.getCredentialEvents.mockResolvedValue({ events: [] });

        const wrapper = mountView();
        await flushPromises();

        // 三路信号：列头文案 / 结构化 testid / 取值单元格文本。三者都不得出现。
        expect(wrapper.text()).not.toContain("来源");
        expect(wrapper.find('[data-testid^="resource-detail-field-source"]').exists()).toBe(false);
        const cells = wrapper.findAll('[data-testid="resource-detail-fields"] dd');
        expect(cells.length).toBeGreaterThan(0);
        expect(cells.some((cell) => cell.text().includes("来源"))).toBe(false);
    });
});
