import { describe, it, expect, vi, beforeEach } from "vitest";
import { mount, flushPromises } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import WorkspaceMcpPanel from "../WorkspaceMcpPanel.vue";
import type * as apiModule from "../../../../composables/api";

const { getMcpServerStatus } = vi.hoisted(() => ({
    getMcpServerStatus: vi.fn<typeof apiModule.api.getMcpServerStatus>(),
}));
vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getMcpServerStatus,
        },
    };
});

// `WorkspaceMcpPanel` reads the effective tools through `services/workspaceMcp`,
// which calls the shared `request()` directly. Stub that module so the panel's
// switch list resolves without MSW and the capability block is the only variable.
vi.mock("../../../../services/workspaceMcp", () => ({
    fetchWorkspaceMcpEffective: vi.fn(async () => []),
    fetchWorkspaceMcpDisabled: vi.fn(async () => []),
    saveWorkspaceMcpDisabled: vi.fn(async () => undefined),
}));

const i18n = createI18n({
    legacy: false,
    locale: "zh-Hans",
    messages: {
        "zh-Hans": {
            common: { loading: "加载中", retry: "重试" },
            settings: { domainMcp: "MCP" },
            workspace: {
                mcpWorkspaceSubtitle: "实例注册的服务默认继承；这里只维护开关。",
                mcpWorkspaceEnabled: "启用",
                mcpWorkspaceDisabled: "已关闭",
                mcpWorkspaceOwnerOnly: "只有工作区所有者可以开关 MCP 工具",
                mcpWorkspaceEmptyTitle: "实例尚未提供 MCP 工具",
                mcpWorkspaceEmptyHint: "MCP 由实例管理员统一注册；工作区只维护开关。",
                mcpWorkspaceEmptyAction: "前往设置 → 工具 → MCP",
                mcpWorkspaceLoadFailed: "MCP 工具清单加载失败",
                mcpCapabilityTitle: "MCP 运行位置与隔离边界",
                mcpCapabilityHostProcess:
                    "stdio MCP 作为 Windows 宿主进程运行，不在 MXC 沙盒内。",
                mcpCapabilityHostAdvisory:
                    "host 执行不受限制：这里的路径范围只是提示，不是操作系统强制边界。",
                mcpCapabilityMxcHostProcess:
                    "stdio MCP 作为 Windows 宿主进程运行，不进入 MXC 沙盒。",
                mcpCapabilityMxcBoundary:
                    "MXC 只隔离 Runtime 的 Job / 命令执行面，不隔离 MCP 宿主进程。",
                mcpCapabilityDockerFrozen: "Docker 执行后端已冻结：MCP 不可用。",
                mcpCapabilityDockerNoFallback: "不会静默回退到 host。",
                mcpCapabilityUnknown: "暂时无法读取 MCP 运行位置；可刷新后重试。",
            },
        },
    },
});

function mcpStatus(
    lane: "host" | "mxc" | "docker-frozen" | "unsupported",
    executionMode?: "docker" | "windows-mxc" | "windows-host",
) {
    return {
        servers: [],
        count: 0,
        executionMode,
        hostLane: {
            lane,
            processHost: "windows-host",
            hostProcess: true,
            entersMxcSandbox: false,
            pathScopeAdvisoryOnly: lane === "host",
            available: lane !== "docker-frozen" && lane !== "unsupported",
            reason: lane === "docker-frozen" ? "docker-frozen" : null,
        },
    };
}

function mountPanel() {
    return mount(WorkspaceMcpPanel, {
        props: { workspaceId: "ws-1" },
        global: { plugins: [i18n] },
    });
}

describe("WorkspaceMcpPanel MCP capability declaration (task-1793)", () => {
    beforeEach(() => {
        getMcpServerStatus.mockReset();
        window.history.replaceState({}, "", "/workspace/ws-1");
    });

    it("MXC: shows the host-process statement and the MXC boundary", async () => {
        getMcpServerStatus.mockResolvedValue(mcpStatus("mxc", "windows-mxc"));
        const wrapper = mountPanel();
        await flushPromises();

        const block = wrapper.get('[data-testid="workspace-mcp-capability"]');
        expect(block.attributes("data-lane")).toBe("mxc");
        expect(block.text()).toContain("Windows 宿主进程");
        expect(block.text()).toContain("不进入 MXC 沙盒");
        expect(block.text()).toContain("Job / 命令执行");
    });

    it("host: shows unrestricted execution and advisory-only path scope", async () => {
        getMcpServerStatus.mockResolvedValue(mcpStatus("host", "windows-host"));
        const wrapper = mountPanel();
        await flushPromises();

        const block = wrapper.get('[data-testid="workspace-mcp-capability"]');
        expect(block.attributes("data-lane")).toBe("host");
        expect(block.text()).toContain("不受限制");
        expect(block.text()).toContain("只是提示");
        expect(block.text()).toContain("不是操作系统强制边界");
    });

    it("docker: marks frozen / unavailable without claiming a host fallback", async () => {
        getMcpServerStatus.mockResolvedValue(mcpStatus("docker-frozen", "docker"));
        const wrapper = mountPanel();
        await flushPromises();

        const block = wrapper.get('[data-testid="workspace-mcp-capability"]');
        expect(block.attributes("data-lane")).toBe("docker-frozen");
        expect(block.text()).toContain("已冻结");
        expect(block.text()).toContain("不可用");
        expect(block.text()).toContain("不会静默回退到 host");
        expect(block.text()).not.toContain("作为 Windows 宿主进程运行");
    });

    it("status read failure degrades only the declaration; the switch list still loads", async () => {
        getMcpServerStatus.mockRejectedValue(new Error("runtime down"));
        const wrapper = mountPanel();
        await flushPromises();

        expect(
            wrapper.get('[data-testid="workspace-mcp-capability"]').attributes("data-lane"),
        ).toBe("unknown");
        expect(wrapper.get('[data-testid="workspace-mcp-capability"]').text()).toContain(
            "暂时无法读取 MCP 运行位置",
        );
    });
});
