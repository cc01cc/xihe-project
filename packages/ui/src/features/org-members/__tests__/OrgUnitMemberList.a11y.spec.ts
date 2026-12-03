import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import type { ApiOrgUnitNode } from "../../../composables/api";

const UNIT: ApiOrgUnitNode = {
    id: "u-a11y",
    name: "研发部",
    parentId: null,
    depth: 0,
    hasChildren: false,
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
        if (url.pathname.endsWith("/members"))
            return Promise.resolve(jsonResponse({ members: [] }));
        if (url.pathname.endsWith("/me/permissions")) {
            return Promise.resolve(jsonResponse({ instancePermissions: [], workspaces: [] }));
        }
        return Promise.resolve(jsonResponse({}));
    });
}

async function mountList() {
    const { default: OrgUnitMemberList } = await import("../components/OrgUnitMemberList.vue");
    const wrapper = mount(OrgUnitMemberList, {
        props: { unit: UNIT },
        global: { plugins: [i18n] },
        attachTo: document.body,
    });
    await flushPromises();
    return wrapper;
}

/**
 * 等价于 Testing Library 的 `getByRole("switch", { name })`：按 ARIA 计算规则，
 * `aria-labelledby` 优先引用可见文本；本仓单测未引入 Testing Library，直接断言同一契约。
 */
function accessibleName(element: Element): string {
    const labelledBy = element.getAttribute("aria-labelledby");
    if (labelledBy) {
        return labelledBy
            .split(/\s+/)
            .map((id) => element.ownerDocument.getElementById(id)?.textContent?.trim() ?? "")
            .join(" ")
            .trim();
    }
    return (element.getAttribute("aria-label") ?? element.textContent ?? "").trim();
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    localStorage.setItem("xihe-token", "test-token");
    vi.restoreAllMocks();
    mockApi();
});

afterEach(() => {
    i18n.global.locale.value = initialLocale;
    vi.restoreAllMocks();
});

describe("OrgUnitMemberList — 含子单元成员开关可访问名（task-1849）", () => {
    it.each([
        ["zh-Hans", "含子单元成员"],
        ["en", "Include sub-unit members"],
    ] as const)("%s：switch 可按角色与名称唯一命中", async (locale, name) => {
        i18n.global.locale.value = locale;
        const wrapper = await mountList();

        const switches = wrapper.findAll('[role="switch"]');
        expect(switches).toHaveLength(1);
        const node = switches[0]!;
        const labelledBy = node.attributes("aria-labelledby");
        expect(labelledBy, "switch 缺 aria-labelledby").toBeTruthy();
        expect(accessibleName(node.element)).toBe(name);
        expect(document.getElementById(labelledBy!)?.textContent?.trim()).toBe(name);
        // 原状态播报与测试标识不变。
        expect(node.attributes("aria-checked")).toBe("true");
        expect(node.attributes("data-testid")).toBe("org-member-descendants");

        wrapper.unmount();
    });
});
