import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { nextTick } from "vue";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import McpBudgetPanel from "../McpBudgetPanel.vue";
import { getMcpBudgetSnapshot, listMcpBudgetCaps, putMcpBudgetCap } from "../McpBudgetApi";

const push = vi.fn<(...args: unknown[]) => Promise<void>>(async () => {});
vi.mock("vue-router", () => ({ useRouter: () => ({ push }) }));

vi.mock("../McpBudgetApi", () => ({
    listMcpBudgetCaps: vi.fn<() => Promise<unknown[]>>(),
    getMcpBudgetSnapshot: vi.fn<() => Promise<unknown>>(),
    putMcpBudgetCap: vi.fn<(input: unknown) => Promise<unknown>>(),
}));

const i18n = createI18n({
    legacy: false,
    locale: "zh-Hans",
    messages: {
        "zh-Hans": {
            settings: {
                instanceResources: {
                    mcpBudget: {
                        title: "MCP 预算",
                        subtitle: "分层预算",
                        scopeInstance: "全平台",
                        scopeWorkspace: "本工作区",
                        scopeSession: "本会话",
                        tokensUnsupported: "MCP 调用没有 token 用量，maxTokens 不可编辑。",
                        usageUnwired: "用量读面未接线。",
                        usageExplanation:
                            "已用与剩余来自同一 MCP 预算账本；MCP 调用没有 token 用量。",
                        usageUnavailable: "当前没有可用的用量读数。",
                        runDerived: "Run 预算只读派生。",
                        metricSummary: "有效上限 {effective} · 已用 {used} · 剩余 {remaining}",
                        source: "来源 {calls} / {bytes}",
                        softTriggered: "已达到软阈值（{pct}%）。",
                        period: "周期",
                        depthLimit: "嵌套深度",
                        runFanoutLimit: "扇出上限",
                        instanceHardBoundsUnwired: "实例硬边界未接线。",
                        hardBoundsTitle: "实例硬边界暂未接线",
                        hardBoundsDetail: "没有读写接口。",
                        childNarrowOnly: "子层只能收紧。",
                        adminOnly: "仅实例管理员可写。",
                        loading: "加载中",
                        loadFailed: "读取失败",
                        empty: "暂无预算",
                        matched: "服务存在",
                        unmatched: "未匹配服务",
                        inheritance: "来源：本层配置；上层在派发时收紧。",
                        runLayerReadOnly: "Run 层只读派生，不能在这里编辑。",
                        openInstance: "打开实例预算",
                        calls: "调用",
                        bytes: "字节",
                        softPct: "软阈值",
                        unlimited: "不设限",
                        edit: "编辑",
                        formTitle: "设置本层预算",
                        server: "MCP 服务",
                        maxCalls: "maxCalls",
                        maxBytes: "maxBytes",
                        blankMeansUnlimited: "留空不设限",
                        save: "保存",
                        saving: "保存中",
                        saved: "已保存",
                        saveFailed: "保存失败",
                        invalidNumber: "数字无效",
                        serverRequired: "服务必填",
                    },
                },
            },
        },
    },
});

function mountPanel(layer: "instance" | "workspace" | "session", canManage = true) {
    setActivePinia(createPinia());
    return mount(McpBudgetPanel, {
        props: {
            layer,
            workspaceId: "ws-1",
            sessionId: "s-1",
            canManage,
            workspaceAdmin: layer === "workspace" ? canManage : false,
        },
        global: { plugins: [i18n] },
    });
}

beforeEach(() => {
    push.mockReset();
    vi.mocked(listMcpBudgetCaps).mockReset();
    vi.mocked(getMcpBudgetSnapshot).mockReset();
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
                    used: 3,
                    configured: 10,
                    effective: 10,
                    remaining: 7,
                    sourceLayer: "workspace",
                },
                bytes: {
                    used: 5,
                    configured: 2048,
                    effective: 2048,
                    remaining: 2043,
                    sourceLayer: "workspace",
                },
                softPct: 80,
                softThresholdTriggered: false,
                period: "month",
                windowStart: "2026-12-01T00:00:00Z",
            },
        ],
    });
    vi.mocked(putMcpBudgetCap).mockReset();
});

describe("McpBudgetPanel (task-1858)", () => {
    it("instance layer reads existing limits and explains token usage", async () => {
        vi.mocked(listMcpBudgetCaps).mockResolvedValue([]);
        const wrapper = mountPanel("instance");
        await flushPromises();
        expect(vi.mocked(listMcpBudgetCaps)).toHaveBeenCalledWith("instance", undefined);
        expect(wrapper.find('[data-testid="mcp-budget-editor"]').exists()).toBe(true);
        expect(wrapper.text()).toContain("maxTokens 不可编辑");
    });

    it("workspace layer lists real caps and displays the wire fields", async () => {
        vi.mocked(listMcpBudgetCaps).mockResolvedValue([
            {
                scopeKind: "workspace",
                scopeId: "ws-1",
                serverName: "playwright",
                maxCalls: 10,
                maxBytes: 2048,
                softPct: 80,
                matchedLiveServer: true,
            },
        ]);
        const wrapper = mountPanel("workspace");
        await flushPromises();
        expect(vi.mocked(listMcpBudgetCaps)).toHaveBeenCalledWith("workspace", "ws-1");
        expect(wrapper.get('[data-testid="mcp-budget-cap-row"]').text()).toContain("playwright");
        expect(wrapper.text()).toContain("10");
        expect(wrapper.text()).toContain("2048");
        expect(wrapper.get('[data-testid="mcp-budget-cap-source"]').text()).toContain("workspace");
        expect(wrapper.get('[data-testid="mcp-budget-usage-calls"]').text()).toContain(
            "有效上限 10",
        );
        expect(wrapper.find('[data-testid="mcp-budget-run-readonly"]').exists()).toBe(true);
    });

    it("saves a workspace cap without ever sending maxTokens", async () => {
        vi.mocked(listMcpBudgetCaps).mockResolvedValue([]);
        vi.mocked(putMcpBudgetCap).mockResolvedValue({
            scopeKind: "workspace",
            scopeId: "ws-1",
            serverName: "playwright",
            maxCalls: 3,
            maxBytes: null,
            softPct: 80,
            matchedLiveServer: false,
        });
        const wrapper = mountPanel("workspace");
        await flushPromises();
        await wrapper.get('[data-testid="mcp-budget-server"]').setValue("playwright");
        await wrapper.get('[data-testid="mcp-budget-max-calls"]').setValue("3");
        await nextTick();
        await flushPromises();
        expect(wrapper.get('[data-testid="mcp-budget-server"]').element).toHaveProperty(
            "value",
            "playwright",
        );
        expect(wrapper.get('[data-testid="mcp-budget-max-calls"]').element).toHaveProperty(
            "value",
            "3",
        );
        await wrapper.get('button[data-testid="mcp-budget-save"]').trigger("click");
        await flushPromises();
        expect(
            wrapper.get('button[data-testid="mcp-budget-save"]').attributes("disabled"),
        ).toBeUndefined();
        expect(wrapper.find('[data-testid="mcp-budget-input-error"]').exists()).toBe(false);
        expect(vi.mocked(putMcpBudgetCap)).toHaveBeenCalled();
        const sent = vi.mocked(putMcpBudgetCap).mock.calls[0]![0] as unknown as Record<
            string,
            unknown
        >;
        expect(sent).not.toHaveProperty("maxTokens");
        expect(sent).toMatchObject({ maxCalls: 3, maxBytes: null, softPct: 80 });
    });

    it("rejects an over-limit softPct locally instead of silently clamping", async () => {
        vi.mocked(listMcpBudgetCaps).mockResolvedValue([]);
        const wrapper = mountPanel("session");
        await flushPromises();
        await wrapper.get('[data-testid="mcp-budget-server"]').setValue("playwright");
        await wrapper.get('[data-testid="mcp-budget-soft-pct"]').setValue("101");
        await wrapper.get('[data-testid="mcp-budget-save"]').trigger("click");
        await flushPromises();
        expect(wrapper.get('[data-testid="mcp-budget-input-error"]').text()).toContain("数字无效");
        expect(vi.mocked(putMcpBudgetCap)).not.toHaveBeenCalled();
    });

    it("points a read-only workspace user at the instance budget instead of a dead end", async () => {
        vi.mocked(listMcpBudgetCaps).mockResolvedValue([]);
        const wrapper = mountPanel("workspace", false);
        await flushPromises();
        const entry = wrapper.get('[data-testid="mcp-budget-instance-entry"]');
        expect(entry.text()).toContain("打开实例预算");
        expect(wrapper.find('[data-testid="mcp-budget-empty"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="mcp-budget-editor"]').exists()).toBe(false);
        await entry.get("button").trigger("click");
        expect(push).toHaveBeenCalledWith({
            path: "/resources/mcp",
            query: { layer: "INSTANCE", tab: "budget", workspaceId: "ws-1" },
        });
    });
});
