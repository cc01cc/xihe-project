import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { ApiError } from "../../../composables/api";
import { i18n } from "../../../i18n";
import ResourceReadinessPanel from "../ResourceReadinessPanel.vue";
import type * as apiModule from "../../../composables/api";
import type * as instanceResourcesModule from "../../../services/instanceResources";

/**
 * task-2134/task-2135: the first-run readiness projection must stay honest.
 *
 * <p>Each read face fails independently: an unreadable Agents list must not turn the Skills
 * section into "empty", and a missing instance-admin capability must render as "unavailable"
 * instead of "no MCP installed".</p>
 */
const mocks = vi.hoisted(() => ({
    getWorkspaceAgents: vi.fn<(workspaceId: string) => Promise<unknown>>(),
    listSkillDefinitions: vi.fn<(scope?: "instance" | "user") => Promise<unknown>>(),
    getAgentSkills:
        vi.fn<(workspaceId: string | null | undefined, principalId: string) => Promise<unknown>>(),
    listInstanceMcpServers: vi.fn<() => Promise<unknown>>(),
    request: vi.fn<(path: string) => Promise<unknown>>(),
    auth: {
        hasInstanceAdminCapability: true,
        currentWorkspaceId: "ws-1" as string | null,
    },
}));

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: mocks.request,
        api: {
            ...actual.api,
            getWorkspaceAgents: mocks.getWorkspaceAgents,
            listSkillDefinitions: mocks.listSkillDefinitions,
            getAgentSkills: mocks.getAgentSkills,
        },
    };
});

vi.mock("../../../services/instanceResources", async (importOriginal) => {
    const actual = await importOriginal<typeof instanceResourcesModule>();
    return { ...actual, listInstanceMcpServers: mocks.listInstanceMcpServers };
});

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => mocks.auth,
}));

function agent(overrides: Record<string, unknown> = {}) {
    return {
        principalId: "principal-1",
        name: "Lead",
        origin: "USER",
        permissionsSnapshot: [],
        bound: true,
        disabled: false,
        isDefault: true,
        createdAt: "2026-12-09T00:00:00Z",
        ...overrides,
    };
}

function definition(skillId: string, name: string) {
    return {
        skillId,
        name,
        description: "",
        definitionScope: { type: "instance", workspaceId: null },
        bodyTokensEst: 10,
        oversize: false,
        trusted: true,
        sourcePath: `skills/${name}.md`,
        contentHash: "hash",
        version: 1,
        attachments: [],
        updatedAt: null,
    };
}

function binding(skillId: string, name: string) {
    return {
        bindingId: `binding-${skillId}`,
        skillId,
        name,
        scopeType: "instance",
        scopeId: null,
        scopeName: null,
    };
}

async function mountPanel() {
    const wrapper = mount(ResourceReadinessPanel, { global: { plugins: [i18n] } });
    await flushPromises();
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    vi.clearAllMocks();
    mocks.auth.hasInstanceAdminCapability = true;
    mocks.auth.currentWorkspaceId = "ws-1";
    mocks.getWorkspaceAgents.mockResolvedValue([agent()]);
    mocks.listSkillDefinitions.mockResolvedValue([
        definition("skill-1", "code-review"),
        definition("skill-2", "create-skill"),
    ]);
    mocks.getAgentSkills.mockResolvedValue([binding("skill-1", "code-review")]);
    mocks.request.mockResolvedValue({ entries: [{ id: "a" }, { id: "b" }, { id: "c" }] });
    mocks.listInstanceMcpServers.mockResolvedValue({
        servers: [
            { id: "mcp-1", name: "browser", enabled: true },
            { id: "mcp-2", name: "docs", enabled: false },
        ],
        count: 2,
    });
});

describe("ResourceReadinessPanel", () => {
    it("projects default agent, skill bindings and MCP counts from the existing read faces", async () => {
        const wrapper = await mountPanel();

        const agents = wrapper.get('[data-testid="resource-readiness-agents"]');
        expect(agents.text()).toContain("共 1 个，默认：Lead");
        expect(agents.text()).toContain("已就绪");

        const skills = wrapper.get('[data-testid="resource-readiness-skills"]');
        expect(skills.text()).toContain("2 个实例技能");
        expect(skills.text()).toContain("默认智能体已绑定 1 个");
        expect(skills.text()).toContain("已绑定");
        expect(skills.text()).toContain("可用");

        const mcp = wrapper.get('[data-testid="resource-readiness-mcp"]');
        expect(mcp.text()).toContain("目录 3 项 · 已装 2 项 · 启用 1 项");
        expect(mocks.getAgentSkills).toHaveBeenCalledWith("ws-1", "principal-1");
        expect(wrapper.get('[data-testid="resource-readiness-third-party-note"]').text()).toContain(
            "第三方资源默认不启用",
        );
    });

    it("keeps a missing instance-admin capability as unavailable instead of zero MCP", async () => {
        mocks.auth.hasInstanceAdminCapability = false;
        const wrapper = await mountPanel();

        const mcp = wrapper.get('[data-testid="resource-readiness-mcp"]');
        expect(mcp.text()).toContain("需要实例管理员权限");
        expect(mcp.text()).toContain("不可用");
        expect(mocks.request).not.toHaveBeenCalled();
        expect(mocks.listInstanceMcpServers).not.toHaveBeenCalled();

        // Agents and Skills are readable for every authenticated caller and stay ready.
        expect(wrapper.get('[data-testid="resource-readiness-agents"]').text()).toContain("已就绪");
        expect(wrapper.get('[data-testid="resource-readiness-skills"]').text()).toContain("已就绪");
    });

    it("isolates a failed Agents read from the Skills projection", async () => {
        mocks.getWorkspaceAgents.mockRejectedValue(
            new ApiError({ code: "AGENT_READ_FAILED", status: 500, requestId: "req-1" }),
        );
        const wrapper = await mountPanel();

        const agents = wrapper.get('[data-testid="resource-readiness-agents"]');
        expect(agents.text()).toContain("读取失败");
        expect(wrapper.get('[data-testid="resource-readiness-agents-error"]').text()).toContain(
            "AGENT_READ_FAILED",
        );

        expect(wrapper.get('[data-testid="resource-readiness-skills"]').text()).toContain(
            "2 个实例技能",
        );
        expect(wrapper.get('[data-testid="resource-readiness-skills"]').text()).toContain(
            "绑定状态暂时不可读",
        );
        expect(mocks.getAgentSkills).not.toHaveBeenCalled();
    });
});
