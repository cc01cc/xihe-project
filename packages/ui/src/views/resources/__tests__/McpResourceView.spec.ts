import { mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import type * as vueRouterModule from "vue-router";
import McpResourceView from "../McpResourceView.vue";
import { i18n } from "../../../i18n";

/**
 * MCP 资源页壳的单测。
 *
 * <p><b>task-145 / DSD-1511（2026-11-20 用户裁定：MVP 前不留「请到别处」的空壳）</b>：
 * D-1432 / task-41 引入的 WORKSPACE 指路卡（`WorkspaceLayerMovedNotice`）整件删除。
 * 本页现在**只剩实例层**；`?layer=WORKSPACE` 与 `?layer=USER` 都由
 * `visibleLayersForResource` 过滤后静默回落到 INSTANCE（不再渲染任何指路节点）。</p>
 *
 * <p>三条承重判据：① WORKSPACE 深链 ⇒ 实例面板在、指路节点为 0；② 退役节点反查为 0
 * （`workspace-layer-moved` / `-action` —— 删干净了，不是「藏起来」）；③ prop 钉层仍盖过 query。</p>
 *
 * <p><b>只读门（`:readonly="!auth.canWriteWorkspace"`）不在本文件了</b> —— 它随面板搬到了
 * 工作区设置页（`features/workspace/__tests__/WorkspaceSettingsView.spec.ts` 钉）。这里保留
 * 一句反向说明，防止下一个人在本文件里再找一遍。</p>
 */
const mocks = vi.hoisted(() => ({
    query: {} as Record<string, unknown>,
    push: vi.fn<(...args: unknown[]) => Promise<void>>(async () => {}),
    replace: vi.fn<(...args: unknown[]) => Promise<void>>(async () => {}),
    admin: { hasInstanceAdminCapability: true },
}));
vi.mock("vue-router", async (importOriginal) => {
    const actual = await importOriginal<typeof vueRouterModule>();
    return {
        ...actual,
        useRoute: () => ({ query: mocks.query }),
        useRouter: () => ({ push: mocks.push, replace: mocks.replace }),
    };
});
vi.mock("../../../components/settings/InstanceMcpPanel.vue", () => ({
    default: { name: "InstanceMcpPanel", template: "<div data-testid='stub-mcp-instance' />" },
}));
vi.mock("../../../features/resources/mcp/McpBudgetPanel.vue", () => ({
    default: {
        name: "McpBudgetPanel",
        props: ["layer", "workspaceId", "canManage"],
        template:
            "<div data-testid='stub-mcp-budget' :data-layer='layer' :data-workspace-id='workspaceId' :data-can-manage='String(canManage)' />",
    },
}));
vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => mocks.admin,
}));

function mountView(props: Record<string, unknown> = {}) {
    return mount(McpResourceView, { props, global: { plugins: [i18n] } });
}

beforeEach(() => {
    setActivePinia(createPinia());
    mocks.query = {};
    mocks.push.mockClear();
    mocks.replace.mockClear();
    mocks.admin.hasInstanceAdminCapability = true;
});

describe("McpResourceView — 层映射（task-145 后：只剩实例层，已迁层静默回落）", () => {
    it("INSTANCE → InstanceMcpPanel", () => {
        mocks.query = { layer: "INSTANCE" };
        expect(mountView().find('[data-testid="stub-mcp-instance"]').exists()).toBe(true);
    });

    it("已迁层深链 ?layer=WORKSPACE ⇒ 静默回落 INSTANCE，且页面上没有任何指路节点", () => {
        mocks.query = { layer: "WORKSPACE" };
        const w = mountView();
        expect(w.find('[data-testid="stub-mcp-instance"]').exists()).toBe(true);
        // 退役节点反查为 0：删除而不是隐藏（CSS 藏起来会在这里露出真身）。
        expect(w.find('[data-testid="workspace-layer-moved"]').exists()).toBe(false);
        expect(w.find('[data-testid="workspace-layer-moved-action"]').exists()).toBe(false);
    });

    it("无 USER 层：?layer=USER 也回落到 INSTANCE（不渲染空页、不 404）", () => {
        mocks.query = { layer: "USER" };
        expect(mountView().find('[data-testid="stub-mcp-instance"]').exists()).toBe(true);
    });

    it("缺省层（无 ?layer=）⇒ 默认可见层 = INSTANCE", () => {
        expect(mountView().find('[data-testid="stub-mcp-instance"]').exists()).toBe(true);
    });

    it("task-210：prop 钉层盖过 ?layer=（深链交给调用方决定）", () => {
        mocks.query = { layer: "WORKSPACE" };
        const w = mountView({ layer: "INSTANCE" });
        expect(w.find('[data-testid="stub-mcp-instance"]').exists()).toBe(true);
    });

    it("budget entry is a real clickable entry with a return path", async () => {
        mocks.query = { layer: "INSTANCE" };
        const w = mountView();
        await w.get('[data-testid="mcp-budget-resource-entry-action"]').trigger("click");
        expect(mocks.replace).toHaveBeenCalledWith({
            query: { layer: "INSTANCE", tab: "budget" },
        });
    });

    it("budget tab is not a dead end: the servers panel is replaced and the button returns", async () => {
        mocks.query = { layer: "INSTANCE", tab: "budget" };
        const w = mountView();
        expect(w.find('[data-testid="mcp-budget-resource-view"]').exists()).toBe(true);
        expect(w.find('[data-testid="stub-mcp-instance"]').exists()).toBe(false);
        const budget = w.get('[data-testid="stub-mcp-budget"]');
        expect(budget.attributes("data-layer")).toBe("instance");
        expect(budget.attributes("data-can-manage")).toBe("true");
        const action = w.get('[data-testid="mcp-budget-resource-entry-action"]');
        expect(action.attributes("aria-pressed")).toBe("true");
        await action.trigger("click");
        expect(mocks.replace).toHaveBeenLastCalledWith({
            query: { layer: "INSTANCE" },
        });
    });

    it("does not expose an instance budget deep link that can only answer 403", () => {
        mocks.admin.hasInstanceAdminCapability = false;
        mocks.query = { layer: "INSTANCE", tab: "budget" };
        const w = mountView();
        expect(w.find('[data-testid="mcp-budget-resource-entry-action"]').exists()).toBe(false);
        expect(w.find('[data-testid="mcp-budget-resource-view"]').exists()).toBe(false);
        expect(w.find('[data-testid="stub-mcp-instance"]').exists()).toBe(true);
    });
});
