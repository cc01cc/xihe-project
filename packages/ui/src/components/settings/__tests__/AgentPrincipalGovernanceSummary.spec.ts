import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import type * as apiModule from "../../../composables/api";
import { api, ApiError, request } from "../../../composables/api";
import { i18n } from "../../../i18n";
import AgentPrincipalGovernanceSummary from "../AgentPrincipalGovernanceSummary.vue";

/**
 * task-1986 — 治理摘要的判据，只钉会静默翻车的契约：
 *   1. 真实端点：治理读面必须带 `workspaceId`，并且四档策略/数据分区来自单条主体读面；
 *   2. 不可读会话仍计数但不泄露标题，run 摘要只来自服务端给的那几个字段；
 *   3. 403 是权限结论、读失败是故障，两者不合并成一个空态；
 *   4. break-glass 入口只由真实 `action:AGENT_OWNER_BREAK_GLASS` 出现；
 *      没有逐资源读取端点时，不伪造「已获准」，也不发请求。
 */

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: vi.fn<typeof apiModule.request>(),
        api: {
            ...actual.api,
            getSelfPermissions: vi.fn<typeof apiModule.api.getSelfPermissions>(),
            listWorkspaceMembers: vi.fn<typeof apiModule.api.listWorkspaceMembers>(),
        },
    };
});

const mockedApi = vi.mocked(api, true);
const mockedRequest = vi.mocked(request, true);

const governancePath = (principalId: string, workspaceId: string): string =>
    `/agent-principals/${principalId}/governance?workspaceId=${workspaceId}`;

/**
 * The component reads two shapes through the same `request`: governance, then the single
 * principal (for the four-tier policy and the partition). Dispatch on the path so a call-site
 * change (dropping `workspaceId`, or reading the wrong principal) fails loudly.
 */
function stubReads(
    governance: Record<string, unknown>,
    principal: Record<string, unknown> = principalView(),
): void {
    mockedRequest.mockImplementation(async (path) => {
        if (path.includes("/governance?")) return governance;
        return principal;
    });
}

const WORKSPACE_ID = "w-0001";
const PRINCIPAL_ID = "p-0001";
const OWNER_ID = "u-owner";

function governanceView(overrides: Record<string, unknown> = {}) {
    return {
        principalId: PRINCIPAL_ID,
        name: "Researcher",
        ownerUserId: OWNER_ID,
        disabled: false,
        disabledAt: null,
        origin: "USER",
        defaultModelProvider: "openai",
        defaultModelName: "gpt-5",
        acceptsDelegation: true,
        binding: { workspaceId: WORKSPACE_ID, bound: true, capSource: "explicit" },
        participationCounts: { all: 3, primary: 2, member: 1, guard: 0 },
        sessions: [
            {
                id: "s-readable",
                title: "可读会话",
                readable: true,
                archived: false,
                role: "MEMBER",
                kind: null,
                spawnedFromSessionId: null,
                spawnedAt: null,
                createdAt: "2026-12-01T00:00:00Z",
                updatedAt: "2026-12-01T00:00:00Z",
            },
            {
                id: "s-hidden",
                title: "hidden-title-must-not-render",
                readable: false,
                archived: false,
                role: "MEMBER",
                kind: null,
                spawnedFromSessionId: null,
                spawnedAt: null,
                createdAt: "2026-12-01T00:00:00Z",
                updatedAt: "2026-12-01T00:00:00Z",
            },
        ],
        delegatedSessionCounts: { all: 2, direct: 1 },
        decisions: [],
        runs: [
            {
                runId: "r-1",
                sessionId: "s-readable",
                status: "succeeded",
                startedAt: "2026-12-02T00:00:00Z",
                finishedAt: "2026-12-02T00:00:05Z",
                trigger: "user",
                origin: "user_submission",
                parentRunId: null,
                errorCode: null,
            },
        ],
        ...overrides,
    };
}

function principalView(overrides: Record<string, unknown> = {}) {
    return {
        principalId: PRINCIPAL_ID,
        name: "Researcher",
        templateId: null,
        templateName: "Research",
        createdAt: "2026-12-01T00:00:00Z",
        disabled: false,
        origin: "USER",
        defaultModelProvider: "openai",
        defaultModelName: "gpt-5",
        acceptsDelegation: true,
        systemPrompt: null,
        dataPartition: "acting_user",
        contentVisibilityPolicy: "break_glass_only",
        ...overrides,
    };
}

function permissionView(atoms: string[], workspaceAtoms: string[] = []) {
    return {
        userId: "u-caller",
        instanceCapabilities: [],
        instancePermissions: atoms.map((actionClass) => ({ actionClass, resource: "*" })),
        workspaces: [
            {
                workspaceId: WORKSPACE_ID,
                permissions: workspaceAtoms.map((actionClass) => ({
                    actionClass,
                    resource: "*",
                })),
            },
        ],
    };
}

function mountSummary(props: Record<string, unknown> = {}) {
    return mount(AgentPrincipalGovernanceSummary, {
        props: {
            principalId: PRINCIPAL_ID,
            workspaceId: WORKSPACE_ID,
            ...props,
        },
        global: { plugins: [i18n] },
    });
}

beforeEach(() => {
    vi.clearAllMocks();
    stubReads(governanceView());
    mockedApi.getSelfPermissions.mockResolvedValue(permissionView([]) as never);
    mockedApi.listWorkspaceMembers.mockResolvedValue([
        {
            userId: OWNER_ID,
            username: "owner",
            email: "owner@local",
            name: "Alice",
            role: "EDITOR",
            createdAt: "2026-12-01T00:00:00Z",
        },
    ] as never);
});

describe("AgentPrincipalGovernanceSummary（task-1986）", () => {
    it("治理读面带 workspaceId；四档策略与分区来自单条主体读面", async () => {
        const wrapper = mountSummary();
        await flushPromises();

        expect(mockedRequest).toHaveBeenCalledWith(governancePath(PRINCIPAL_ID, WORKSPACE_ID));
        expect(mockedRequest).toHaveBeenCalledWith(`/agent-principals/${PRINCIPAL_ID}`);
        expect(wrapper.find('[data-testid="agent-governance-owner"]').text()).toContain("Alice");
        expect(wrapper.find('[data-testid="agent-governance-partition"]').text()).toContain(
            "被授权用户分区",
        );
        const policy = wrapper.find('[data-testid="agent-governance-content-policy"]');
        expect(policy.attributes("data-policy")).toBe("break_glass_only");
        expect(policy.text()).toContain("仅 break-glass");
    });

    it("不可读会话仍计数、标题不泄出；run 摘要只渲染服务端给的最小字段", async () => {
        const wrapper = mountSummary();
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-governance-sessions-count"]').text()).toContain(
            "共 3 个会话",
        );
        expect(wrapper.find('[data-testid="agent-governance-redacted"]').text()).toContain(
            "其中 1 个会话",
        );
        expect(
            wrapper.find('[data-testid="agent-governance-session-s-readable"]').text(),
        ).toContain("可读会话");
        expect(wrapper.find('[data-testid="agent-governance-session-s-hidden"]').text()).toContain(
            "该会话对你不可见",
        );
        expect(wrapper.text()).not.toContain("hidden-title-must-not-render");
        const run = wrapper.find('[data-testid="agent-governance-run-r-1"]');
        expect(run.exists()).toBe(true);
        expect(run.text()).toContain("成功");
        expect(run.text()).toContain("user");
        expect(wrapper.text()).not.toContain("prompt");
        expect(wrapper.find('[data-testid="agent-governance-proxy-decision"]').text()).toContain(
            "无法从治理摘要读取",
        );
    });

    it("渲染真实代决记录：代你决策、结果、置信度、可回滚性与依据", async () => {
        stubReads(
            governanceView({
                decisions: [
                    {
                        id: "d-1",
                        principalId: PRINCIPAL_ID,
                        onBehalfOfUserId: "u-member",
                        subjectKind: "approval",
                        subjectId: "approval-1",
                        outcome: "allow",
                        confidence: 0.92,
                        reversible: true,
                        basisRefs: ["policy:low-risk", "memory:preference"],
                        reason: "low-risk reversible write within the grant",
                        createdAt: "2026-12-09T08:00:00Z",
                    },
                ],
            }),
        );
        const wrapper = mountSummary();
        await flushPromises();

        const row = wrapper.get('[data-testid="agent-governance-decision-d-1"]');
        expect(row.text()).toContain("代你决策");
        expect(row.text()).toContain("允许");
        expect(row.text()).toContain("审批请求");
        expect(row.text()).toContain("置信度 92%");
        expect(row.text()).toContain("可回滚");
        expect(row.text()).toContain("low-risk reversible write");
        await row.get('[data-testid="agent-governance-decision-basis-d-1"]').trigger("click");
        expect(row.text()).toContain("policy:low-risk");
        expect(wrapper.find('[data-testid="agent-governance-decisions-empty"]').exists()).toBe(
            false,
        );
    });

    it("代决记录为空时显示空态，不伪造历史", async () => {
        const wrapper = mountSummary();
        await flushPromises();

        expect(wrapper.get('[data-testid="agent-governance-decisions-empty"]').text()).toContain(
            "没有可展示的代理决策记录",
        );
    });

    it("403 是权限结论：显示无权态，不把读失败画成空列表", async () => {
        mockedRequest.mockRejectedValue(
            new ApiError({
                status: 403,
                code: "WORKSPACE_FORBIDDEN",
                detail: "forbidden",
                requestId: "test-request",
            }),
        );
        const wrapper = mountSummary();
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-governance-forbidden"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="agent-governance-runs-empty"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="agent-governance-error"]').exists()).toBe(false);
    });

    it("普通成员在抽屉里看不到 403 块；绑定页仍保留显式结论", async () => {
        mockedRequest.mockRejectedValue(
            new ApiError({
                status: 403,
                code: "WORKSPACE_FORBIDDEN",
                detail: "forbidden",
                requestId: "test-request",
            }),
        );
        const wrapper = mountSummary({ hideWhenForbidden: true });
        await flushPromises();
        expect(wrapper.find('[data-testid="agent-governance-summary"]').exists()).toBe(false);
        expect(mockedRequest).toHaveBeenCalledTimes(2);
    });

    it("读失败给诊断面错误块与重试，不写「无权限」", async () => {
        mockedRequest.mockRejectedValue(new Error("boom"));
        const wrapper = mountSummary();
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-governance-error"]').exists()).toBe(true);
        expect(wrapper.text()).not.toContain("无权限");
        await wrapper.find('[data-testid="agent-governance-retry"]').trigger("click");
        await flushPromises();
        expect(mockedRequest).toHaveBeenCalledTimes(4);
    });

    it("break-glass 入口只由真实原子出现；没有逐资源端点时不发请求、不画已获准", async () => {
        const withoutAtom = mountSummary();
        await flushPromises();
        expect(withoutAtom.find('[data-testid="agent-governance-break-glass"]').exists()).toBe(
            false,
        );

        mockedApi.getSelfPermissions.mockResolvedValue(
            permissionView([], ["action:AGENT_OWNER_BREAK_GLASS"]) as never,
        );
        const withAtom = mountSummary();
        await flushPromises();
        expect(withAtom.find('[data-testid="agent-governance-break-glass"]').exists()).toBe(true);
        expect(
            withAtom.find('[data-testid="agent-governance-break-glass-unavailable"]').exists(),
        ).toBe(true);
        expect(withAtom.find('[data-testid="agent-governance-break-glass-open"]').exists()).toBe(
            false,
        );
        // One mount without the atom + one with it: two reads each, no break-glass request.
        expect(mockedRequest).toHaveBeenCalledTimes(4);
        expect(mockedApi.getSelfPermissions).toHaveBeenCalledTimes(2);
    });

    it("投影里没有原子时不猜权限；入口保持隐藏", async () => {
        mockedApi.getSelfPermissions.mockResolvedValue(
            permissionView(["action:AGENT_GOVERNANCE_READ"]) as never,
        );
        const wrapper = mountSummary();
        await flushPromises();
        expect(wrapper.find('[data-testid="agent-governance-break-glass"]').exists()).toBe(false);
    });

    it("未选择工作区时不发治理请求", async () => {
        const wrapper = mountSummary({ workspaceId: "" });
        await flushPromises();
        expect(wrapper.find('[data-testid="agent-governance-need-workspace"]').exists()).toBe(true);
        expect(mockedRequest).not.toHaveBeenCalled();
    });

    it("Owner 名解析失败时显示短码 + 名称不可见，不把 UUID 当名字", async () => {
        mockedApi.listWorkspaceMembers.mockRejectedValue(new Error("roster down"));
        const wrapper = mountSummary();
        await flushPromises();
        const owner = wrapper.find('[data-testid="agent-governance-owner"]');
        expect(owner.text()).not.toContain("Alice");
        expect(owner.find('[data-testid="agent-governance-owner-name-unavailable"]').exists()).toBe(
            true,
        );
    });
});
