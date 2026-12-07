import { describe, it, expect, vi, beforeEach } from "vitest";
import { mount, flushPromises } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import WorkspaceMcpPanel from "../WorkspaceMcpPanel.vue";
import type * as apiModule from "../../../../composables/api";
import { fetchWorkspaceMcpEffective } from "../../../../services/workspaceMcp";
import type * as workspaceMcpModule from "../../../../services/workspaceMcp";
import type * as mcpBudgetModule from "../../../resources/mcp/McpBudgetApi";
import { getMcpBudgetSnapshot } from "../../../resources/mcp/McpBudgetApi";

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
vi.mock("vue-router", () => ({
    useRouter: () => ({ push: vi.fn<(...args: unknown[]) => Promise<void>>(async () => {}) }),
}));

// `WorkspaceMcpPanel` reads the effective tools through `services/workspaceMcp`,
// which calls the shared `request()` directly. Stub that module so the panel's
// switch list resolves without MSW and the capability block is the only variable.
vi.mock("../../../../services/workspaceMcp", () => ({
    fetchWorkspaceMcpEffective: vi.fn<typeof workspaceMcpModule.fetchWorkspaceMcpEffective>(
        async () => [],
    ),
    fetchWorkspaceMcpDisabled: vi.fn<typeof workspaceMcpModule.fetchWorkspaceMcpDisabled>(
        async () => [],
    ),
    saveWorkspaceMcpDisabled: vi.fn<typeof workspaceMcpModule.saveWorkspaceMcpDisabled>(
        async () => undefined,
    ),
}));

vi.mock("../../../resources/mcp/McpBudgetApi", () => ({
    listMcpBudgetCaps: vi.fn<typeof mcpBudgetModule.listMcpBudgetCaps>(async () => []),
    getMcpBudgetSnapshot: vi.fn<typeof mcpBudgetModule.getMcpBudgetSnapshot>(),
    putMcpBudgetCap: vi.fn<typeof mcpBudgetModule.putMcpBudgetCap>(),
}));

const i18n = createI18n({
    legacy: false,
    locale: "zh-Hans",
    messages: {
        "zh-Hans": {
            common: { loading: "加载中", retry: "重试" },
            settings: {
                domainMcp: "MCP",
                instanceResources: {
                    mcpBudget: {
                        title: "MCP 预算",
                        subtitle: "分层预算",
                        scopeWorkspace: "本工作区",
                        scopeInstance: "全平台",
                        scopeSession: "本会话",
                        tokensUnsupported: "MCP 调用没有 token 用量。",
                        childNarrowOnly: "子层只能收紧。",
                        usageUnwired: "用量读面未接线。",
                        usageExplanation: "已用与剩余来自同一 MCP 预算账本。",
                        runDerived: "Run 预算只读派生。",
                        usageUnavailable: "当前没有可用的用量读数。",
                        metricSummary: "有效上限 {effective} · 已用 {used} · 剩余 {remaining}",
                        source: "来源 {calls} / {bytes}",
                        adminOnly: "仅实例管理员可写。",
                        openInstance: "打开实例预算",
                        empty: "暂无预算",
                        runLayerReadOnly: "Run 层只读派生。",
                        loading: "正在读取预算…",
                        loadFailed: "预算读取失败。",
                        matched: "端服务存在",
                        unmatched: "未匹配服务",
                        softTriggered: "已达到软阈值（{pct}%）。",
                        period: "统计周期",
                        depthLimit: "最大嵌套深度",
                        runFanoutLimit: "Run 并发扇出上限",
                        calls: "调用上限",
                        bytes: "字节上限",
                        softPct: "软阈值",
                        unlimited: "不设限",
                        edit: "编辑",
                        formTitle: "设置本层预算",
                        server: "MCP 服务",
                        maxCalls: "maxCalls（留空 = 本层不设限）",
                        maxBytes: "maxBytes（留空 = 本层不设限）",
                        blankMeansUnlimited: "留空表示本层不设置上限，继续继承上层。",
                        invalidNumber: "请输入 0 或更大的整数。",
                        serverRequired: "请选择或填写 MCP 服务名。",
                        save: "保存预算",
                        saving: "保存中…",
                        saved: "预算已保存",
                        saveFailed: "预算保存失败，请重试。",
                    },
                },
            },
            workspace: {
                mcpWorkspaceSubtitle: "实例注册的服务默认继承；这里只维护开关。",
                mcpWorkspaceEnabled: "启用",
                mcpWorkspaceDisabled: "已关闭",
                mcpWorkspaceEnable: "启用 {name}",
                mcpWorkspaceDisable: "关闭 {name}",
                mcpWorkspaceOwnerOnly: "只有工作区所有者可以开关 MCP 工具",
                mcpWorkspaceEmptyTitle: "实例尚未提供 MCP 工具",
                mcpWorkspaceEmptyHint: "MCP 由实例管理员统一注册；工作区只维护开关。",
                mcpWorkspaceEmptyAction: "前往设置 → 工具 → MCP",
                mcpWorkspaceLoadFailed: "MCP 工具清单加载失败",
                mcpCapabilityTitle: "MCP 运行位置与隔离边界",
                mcpCapabilityHostProcess: "stdio MCP 作为 Windows 宿主进程运行，不在 MXC 沙盒内。",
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

function mountPanel(props: Record<string, unknown> = {}) {
    setActivePinia(createPinia());
    return mount(WorkspaceMcpPanel, {
        props: { workspaceId: "ws-1", canManage: true, ...props },
        global: { plugins: [i18n] },
    });
}

describe("WorkspaceMcpPanel MCP capability declaration (task-1793)", () => {
    beforeEach(() => {
        getMcpServerStatus.mockReset();
        vi.mocked(fetchWorkspaceMcpEffective).mockReset();
        vi.mocked(fetchWorkspaceMcpEffective).mockResolvedValue([]);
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

    it("keeps the workspace budget surface separate from the switch list", async () => {
        getMcpServerStatus.mockResolvedValue(mcpStatus("host", "windows-host"));
        const wrapper = mountPanel();
        await flushPromises();

        const budget = wrapper.get('[data-testid="mcp-budget-panel"]');
        expect(budget.attributes("data-layer")).toBe("workspace");
        expect(budget.text()).toContain("本工作区");
        expect(wrapper.find('[data-testid="workspace-mcp-row"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="mcp-budget-editor"]').exists()).toBe(true);
    });

    it("shows inherited effective budget rows when this layer has no caps yet", async () => {
        getMcpServerStatus.mockResolvedValue(mcpStatus("host", "windows-host"));
        vi.mocked(fetchWorkspaceMcpEffective).mockResolvedValue([
            { name: "playwright", transport: "stdio", providerLabel: "", enabled: true },
        ]);
        vi.mocked(getMcpBudgetSnapshot).mockResolvedValue({
            serverName: "playwright",
            period: "month",
            windowStart: "2026-12-01T00:00:00Z",
            depthLimit: 8,
            runFanoutLimit: 8,
            layers: [
                {
                    kind: "workspace",
                    scopeId: "ws-1",
                    serverName: "playwright",
                    calls: {
                        used: 2,
                        configured: null,
                        effective: 100,
                        remaining: 98,
                        sourceLayer: "instance",
                    },
                    bytes: {
                        used: 512,
                        configured: null,
                        effective: 4096,
                        remaining: 3584,
                        sourceLayer: "instance",
                    },
                    softPct: 80,
                    softThresholdTriggered: false,
                    period: "month",
                    windowStart: "2026-12-01T00:00:00Z",
                },
            ],
        });
        const wrapper = mountPanel();
        await flushPromises();

        expect(wrapper.find('[data-testid="mcp-budget-empty"]').exists()).toBe(false);
        const row = wrapper.get('[data-testid="mcp-budget-cap-row"]');
        expect(row.text()).toContain("playwright");
        expect(wrapper.get('[data-testid="mcp-budget-usage-calls"]').text()).toContain(
            "有效上限 100",
        );
        expect(wrapper.get('[data-testid="mcp-budget-cap-source"]').text()).toContain("instance");
    });

    it("does not hide the workspace budget when the MCP tool list fails", async () => {
        getMcpServerStatus.mockResolvedValue(mcpStatus("host", "windows-host"));
        vi.mocked(fetchWorkspaceMcpEffective).mockRejectedValueOnce(new Error("runtime down"));
        const wrapper = mountPanel();
        await flushPromises();

        expect(wrapper.text()).toContain("MCP 工具清单加载失败");
        expect(wrapper.find('[data-testid="mcp-budget-panel"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="mcp-budget-empty"]').exists()).toBe(true);
    });

    it("keeps the workspace budget read-only for a caller without write access", async () => {
        getMcpServerStatus.mockResolvedValue(mcpStatus("host", "windows-host"));
        const wrapper = mountPanel({ canManage: false });
        await flushPromises();

        expect(wrapper.find('[data-testid="mcp-budget-panel"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="mcp-budget-editor"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="mcp-budget-readonly"]').text()).toContain(
            "仅实例管理员可写。",
        );
    });
});
