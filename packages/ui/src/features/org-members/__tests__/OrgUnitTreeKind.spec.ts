import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import type { ApiOrgUnitNode } from "../../../composables/api";
import { ORG_TREE_EXPANDED_KEY } from "../composables/useOrgUnitTree";

/**
 * task-1909 ⑤：组织树区分 `central` 与 `team`。
 *
 * 判据落在 `kind` 这一条服务端事实上：默认名称与类型标签相同时不重复挂徽标，
 * 重命名后的中枢组才显示类型徽标；普通业务组不带；
 * `kind` 缺省（旧的 wire 响应或未建模的夹具）时不渲染任何标识，保持 1909 之前的外观，
 * 不能把缺失当成第四种值。
 */

const CENTRAL: ApiOrgUnitNode = {
    id: "u-central",
    name: "中枢组",
    parentId: null,
    depth: 0,
    hasChildren: true,
    kind: "central",
};

const TREE: Record<string, ApiOrgUnitNode[]> = {
    "u-central": [
        {
            id: "u-leads",
            name: "负责人组",
            parentId: "u-central",
            depth: 1,
            hasChildren: false,
            kind: "team",
        },
        { id: "u-legacy", name: "旧单元", parentId: "u-central", depth: 1, hasChildren: false },
    ],
};

const initialLocale = i18n.global.locale.value;

function jsonResponse(body: unknown): Response {
    return new Response(JSON.stringify(body), {
        status: 200,
        headers: { "content-type": "application/json" },
    });
}

function mockApi() {
    vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
        const raw =
            typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
        const url = new URL(raw, "http://localhost");
        if (url.pathname.endsWith("/org-units")) {
            const parentId = url.searchParams.get("parentId");
            if (parentId === null) return Promise.resolve(jsonResponse({ nodes: [CENTRAL] }));
            return Promise.resolve(jsonResponse({ nodes: TREE[parentId] ?? [] }));
        }
        return Promise.resolve(jsonResponse({ nodes: [], members: [] }));
    });
}

async function mountTree() {
    const { default: OrgUnitTreePanel } = await import("../components/OrgUnitTreePanel.vue");
    const wrapper = mount(OrgUnitTreePanel, {
        props: { selectedId: null },
        global: { plugins: [i18n] },
        attachTo: document.body,
    });
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    localStorage.setItem("xihe-token", "test-token");
    // task-1684 首访默认展开根 + 第 1 层；显式固定下来，免得用例依赖那条默认。
    localStorage.setItem(ORG_TREE_EXPANDED_KEY, JSON.stringify(["u-central"]));
    CENTRAL.name = "中枢组";
    vi.restoreAllMocks();
    mockApi();
});

afterEach(() => {
    i18n.global.locale.value = initialLocale;
    vi.restoreAllMocks();
});

describe("OrgUnitTreePanel — 中枢组标识（task-1909 ⑤）", () => {
    it.each([
        ["zh-Hans", "中枢组"],
        ["en", "Central group"],
    ] as const)("%s：默认中枢组名称与类型标签相同 ⇒ 不重复渲染徽标", async (locale, label) => {
        i18n.global.locale.value = locale;
        CENTRAL.name = label;
        const wrapper = await mountTree();

        expect(wrapper.find('[data-testid="org-tree-kind-u-central"]').exists()).toBe(false);
        const centralLabel = wrapper.get('[data-testid="org-tree-label-u-central"]');
        expect(centralLabel.attributes("title")).toBe(i18n.global.t("orgMembers.kindCentralTitle"));

        // 展开后：普通业务组（team）与未建模 kind 的旧单元都不带徽标。
        const toggle = wrapper.find('[data-testid="org-tree-toggle-u-central"]');
        if (toggle.exists()) {
            await toggle.trigger("click");
            await flushPromises();
        }
        expect(wrapper.find('[data-testid="org-tree-kind-u-leads"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="org-tree-kind-u-legacy"]').exists()).toBe(false);

        wrapper.unmount();
    });

    it("重命名后的中枢组显示类型徽标，普通业务组仍不带", async () => {
        i18n.global.locale.value = "zh-Hans";
        CENTRAL.name = "核心团队";
        const wrapper = await mountTree();

        const centralBadge = wrapper.get('[data-testid="org-tree-kind-u-central"]');
        expect(centralBadge.attributes("data-kind")).toBe("central");
        expect(centralBadge.text()).toBe("中枢组");

        const toggle = wrapper.find('[data-testid="org-tree-toggle-u-central"]');
        if (toggle.exists()) {
            await toggle.trigger("click");
            await flushPromises();
        }
        expect(wrapper.find('[data-testid="org-tree-kind-u-leads"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="org-tree-kind-u-legacy"]').exists()).toBe(false);

        wrapper.unmount();
    });
});
