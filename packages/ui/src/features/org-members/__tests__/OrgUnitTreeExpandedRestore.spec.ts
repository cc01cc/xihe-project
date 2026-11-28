import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { i18n } from "../../../i18n";
import { ORG_TREE_EXPANDED_KEY } from "../composables/useOrgUnitTree";

/**
 * task-1418 行为反证：**展开集恢复与 id 顺序无关**。
 *
 * <p>缺陷形态（用户 2026-11-28 截图）：localStorage 里 `[子, 父]` 时，子 id 在其父被加载前
 * 不在树里 ⇒ `ensureChildren` 的 `findItem` 落空 ⇒ 静默 return ⇒ 父随后加载，但子的子层
 * 再没人拉 ⇒ chevron 向下、内容为空。</p>
 *
 * <p>因此判据**不能**是「源码里写了 ensureChildren」（task-1400 M6 的静态正则就是这么降级的），
 * 必须是：预置 `[子, 父]` ⇒ 挂载后**不点任何 chevron** ⇒ 孙节点已经渲染出来。
 * 同一用例在修前必红（红读数留在证据目录）。</p>
 */

const ROOT = { id: "o-root", name: "默认组织", parentId: null, depth: 0, hasChildren: true };
const CHILD = { id: "o-child", name: "负责人组", parentId: "o-root", depth: 1, hasChildren: true };
const GRAND = {
    id: "o-grand",
    name: "负责人 A",
    parentId: "o-child",
    depth: 2,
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

function deepHandler(url: URL) {
    if (url.searchParams.get("q")) {
        // 搜索命中：扁平返回一个「自身还有子节点」的单元（要求 3 的搜索态探针）。
        return { status: 200, body: { nodes: [CHILD] } };
    }
    const parentId = url.searchParams.get("parentId");
    if (parentId === "o-root") return { status: 200, body: { nodes: [CHILD] } };
    if (parentId === "o-child") return { status: 200, body: { nodes: [GRAND] } };
    if (parentId) return { status: 200, body: { nodes: [] } };
    return { status: 200, body: { nodes: [ROOT] } };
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

describe("组织树展开集恢复（task-1418：与 id 顺序无关）", () => {
    it("展开集是 [子, 父] 顺序 ⇒ 不点 chevron 也要把孙节点拉出来", async () => {
        localStorage.setItem(ORG_TREE_EXPANDED_KEY, JSON.stringify(["o-child", "o-root"]));
        mockFetch(deepHandler);

        const wrapper = await mountPanel();

        // 子层被拉过 ⇒ 第 3 层真的在树上（不是「chevron 展开但空」）。
        expect(calls).toContain("/api/v1/org-units?parentId=o-child");
        expect(wrapper.find('[data-testid="org-tree-node-o-grand"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("展开集是 [父, 子] 顺序（对照组）⇒ 同样拉到孙节点", async () => {
        localStorage.setItem(ORG_TREE_EXPANDED_KEY, JSON.stringify(["o-root", "o-child"]));
        mockFetch(deepHandler);

        const wrapper = await mountPanel();

        expect(calls).toContain("/api/v1/org-units?parentId=o-child");
        expect(wrapper.find('[data-testid="org-tree-node-o-grand"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("三层嵌套、id 倒序排 ⇒ 仍收敛到最深层（fixed-point 不止处理一层）", async () => {
        localStorage.setItem(
            ORG_TREE_EXPANDED_KEY,
            JSON.stringify(["o-grand", "o-child", "o-root"]),
        );
        mockFetch(deepHandler);

        const wrapper = await mountPanel();

        // 叶子没有 hasChildren，不该为它发请求；但更深的祖先必须都拉过。
        expect(calls).toContain("/api/v1/org-units?parentId=o-root");
        expect(calls).toContain("/api/v1/org-units?parentId=o-child");
        expect(calls).not.toContain("/api/v1/org-units?parentId=o-grand");
        wrapper.unmount();
    });

    it("搜索态扁平渲染：残留展开 id 不得给搜索命中造出「点了没反应」的 chevron", async () => {
        localStorage.setItem(ORG_TREE_EXPANDED_KEY, JSON.stringify(["o-root", "o-child"]));
        mockFetch(deepHandler);

        const wrapper = await mountPanel();
        await wrapper.get('[data-testid="org-tree-search"]').setValue("负责");
        await new Promise((resolve) => setTimeout(resolve, 250));
        await flushPromises();
        await flushPromises();

        // 搜索命中是扁平结果：{CHILD} 自身 hasChildren=true，但扁平态没有子列表可展开
        // ⇒ 不该出现 chevron（否则就是「箭头能点、点了空」的同形缺陷）。
        expect(wrapper.find('[data-testid="org-tree-node-o-child"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="org-tree-toggle-o-child"]').exists()).toBe(false);
        wrapper.unmount();
    });
});
