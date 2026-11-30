import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { i18n } from "../../../i18n";
import {
    ORG_TREE_EXPANDED_KEY,
    ORG_TREE_FIRST_VISIT_NODE_LIMIT,
} from "../composables/useOrgUnitTree";

const ROOT = {
    id: "u-root",
    name: "研发部",
    parentId: null,
    depth: 0,
    hasChildren: true,
};
const CHILD = {
    id: "u-child",
    name: "平台组",
    parentId: "u-root",
    depth: 1,
    hasChildren: true,
};
const GRAND = {
    id: "u-grand",
    name: "存储组",
    parentId: "u-child",
    depth: 2,
    hasChildren: false,
};
const ROOT2 = {
    id: "u-root2",
    name: "数据部",
    parentId: null,
    depth: 0,
    hasChildren: false,
};

let calls: string[] = [];

function mockFetch(handler: (url: URL) => { status: number; body: unknown }) {
    calls = [];
    vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
        const raw =
            typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
        const url = new URL(raw, "http://localhost");
        calls.push(url.pathname + url.search);
        const { status, body } = handler(url);
        return Promise.resolve(
            new Response(JSON.stringify(body), {
                status,
                headers: { "content-type": "application/json" },
            }),
        );
    });
}

function defaultHandler(url: URL) {
    const parentId = url.searchParams.get("parentId");
    if (parentId === "u-root") return { status: 200, body: { nodes: [CHILD] } };
    if (parentId === "u-child") return { status: 200, body: { nodes: [GRAND] } };
    if (parentId) return { status: 200, body: { nodes: [] } };
    return { status: 200, body: { nodes: [ROOT, ROOT2] } };
}

async function mountPanel() {
    const { default: OrgUnitTreePanel } = await import("../components/OrgUnitTreePanel.vue");
    const wrapper = mount(OrgUnitTreePanel, {
        global: { plugins: [i18n] },
        attachTo: document.body,
    });
    await flushPromises();
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
    vi.restoreAllMocks();
});

describe("组织树首访展开与动作显示（task-1684）", () => {
    it("首访展开根 + 第 1 层，不继续预取第 2 层，也不写 localStorage", async () => {
        mockFetch(defaultHandler);
        const wrapper = await mountPanel();

        await vi.waitFor(() => {
            expect(wrapper.find('[data-testid="org-tree-label-u-child"]').exists()).toBe(true);
        });
        expect(wrapper.find('[data-testid="org-tree-label-u-grand"]').exists()).toBe(false);
        expect(calls).toContain("/api/v1/org-units?parentId=u-root");
        expect(calls).not.toContain("/api/v1/org-units?parentId=u-child");
        expect(localStorage.getItem(ORG_TREE_EXPANDED_KEY)).toBeNull();
        expect(wrapper.find('[data-testid="org-tree-first-visit-hint"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("localStorage 有显式空展开集 ⇒ 尊重用户状态，不做首访展开", async () => {
        localStorage.setItem(ORG_TREE_EXPANDED_KEY, "[]");
        mockFetch(defaultHandler);
        const wrapper = await mountPanel();

        expect(wrapper.find('[data-testid="org-tree-label-u-child"]').exists()).toBe(false);
        expect(calls).not.toContain("/api/v1/org-units?parentId=u-root");
        wrapper.unmount();
    });

    it("localStorage 有展开集 ⇒ 只恢复该集，不追加首访默认值", async () => {
        localStorage.setItem(ORG_TREE_EXPANDED_KEY, JSON.stringify(["u-root"]));
        mockFetch(defaultHandler);
        const wrapper = await mountPanel();

        await vi.waitFor(() => {
            expect(wrapper.find('[data-testid="org-tree-label-u-child"]').exists()).toBe(true);
        });
        expect(calls).toContain("/api/v1/org-units?parentId=u-root");
        expect(wrapper.find('[data-testid="org-tree-label-u-grand"]').exists()).toBe(false);
        expect(JSON.parse(localStorage.getItem(ORG_TREE_EXPANDED_KEY) ?? "[]")).toEqual(["u-root"]);
        wrapper.unmount();
    });

    it("第 1 层节点数超过预算 ⇒ 只展示根并提示，不展开大分支", async () => {
        const manyChildren = Array.from(
            { length: ORG_TREE_FIRST_VISIT_NODE_LIMIT + 10 },
            (_, index) => ({
                id: `u-child-${index}`,
                name: `子单元 ${index}`,
                parentId: "u-root",
                depth: 1,
                hasChildren: false,
            }),
        );
        mockFetch((url) => {
            const parentId = url.searchParams.get("parentId");
            if (parentId === "u-root") return { status: 200, body: { nodes: manyChildren } };
            if (parentId) return { status: 200, body: { nodes: [] } };
            return { status: 200, body: { nodes: [ROOT] } };
        });
        const wrapper = await mountPanel();

        await vi.waitFor(() => {
            expect(wrapper.find('[data-testid="org-tree-first-visit-hint"]').exists()).toBe(true);
        });
        expect(wrapper.find('[data-testid="org-tree-label-u-child-0"]').exists()).toBe(false);
        expect(calls).toContain("/api/v1/org-units?parentId=u-root");
        expect(localStorage.getItem(ORG_TREE_EXPANDED_KEY)).toBeNull();
        wrapper.unmount();
    });

    it("0 个根节点 ⇒ 不崩溃、不提示；1 个无子层根节点 ⇒ 不预取", async () => {
        mockFetch((url) => {
            if (url.searchParams.get("parentId")) return { status: 200, body: { nodes: [] } };
            return { status: 200, body: { nodes: [] } };
        });
        const empty = await mountPanel();
        expect(empty.find('[data-testid="org-tree-empty"]').exists()).toBe(true);
        expect(empty.find('[data-testid="org-tree-first-visit-hint"]').exists()).toBe(false);
        empty.unmount();

        mockFetch((url) => {
            if (url.searchParams.get("parentId")) return { status: 200, body: { nodes: [] } };
            return { status: 200, body: { nodes: [{ ...ROOT, hasChildren: false }] } };
        });
        const single = await mountPanel();
        expect(single.find('[data-testid="org-tree-label-u-root"]').exists()).toBe(true);
        expect(calls).toEqual(["/api/v1/org-units"]);
        expect(single.find('[data-testid="org-tree-first-visit-hint"]').exists()).toBe(false);
        single.unmount();
    });

    it("动作按钮只在选中行常显；hover/focus 只预览，点行选中后触屏也可用", async () => {
        mockFetch(defaultHandler);
        const wrapper = await mountPanel();

        // 首根自动选中 ⇒ 它的动作常显；另一根未选中且未 hover ⇒ 动作不在 DOM。
        expect(wrapper.find('[data-testid="org-tree-add-child-u-root"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="org-tree-add-child-u-root2"]').exists()).toBe(false);

        const secondRow = wrapper.get('[data-testid="org-tree-node-u-root2"]');
        await secondRow.trigger("mouseenter");
        expect(wrapper.find('[data-testid="org-tree-add-child-u-root2"]').exists()).toBe(true);
        await secondRow.trigger("mouseleave");
        expect(wrapper.find('[data-testid="org-tree-add-child-u-root2"]').exists()).toBe(false);

        await secondRow.trigger("focusin");
        expect(wrapper.find('[data-testid="org-tree-add-child-u-root2"]').exists()).toBe(true);
        await secondRow.trigger("focusout");
        expect(wrapper.find('[data-testid="org-tree-add-child-u-root2"]').exists()).toBe(false);

        // 触屏没有 hover：点行标签选中该行后，动作常显。
        await wrapper.get('[data-testid="org-tree-label-u-root2"]').trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="org-tree-add-child-u-root2"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="org-tree-rename-u-root2"]').exists()).toBe(true);
        wrapper.unmount();
    });
});
