import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import type { ApiOrgUnitNode, ApiOrgUnitMember } from "../../../composables/api";

/**
 * task-1909 ⑥：组织成员页对守卫（`origin=SYSTEM_PRESET` 的内建智能体）增加「系统预置」
 * 标识；普通智能体（`origin=USER`）不出现该标识，避免把用户自建智能体误标成系统预置。
 *
 * 判据只落在「服务端 `origin` 投影」这一条事实：夹具里两种智能体的 `memberKind` 相同、
 * `displayName` 不暗示来源，若实现偷偷按名字或 id 推断，本用例会红。
 */

const UNIT: ApiOrgUnitNode = {
    id: "u-preset",
    name: "中枢组",
    parentId: null,
    depth: 0,
    hasChildren: false,
};

const MEMBERS: ApiOrgUnitMember[] = [
    {
        memberKind: "agent_principal",
        memberId: "guard-1",
        orgUnitId: "u-preset",
        displayName: "守卫",
        origin: "SYSTEM_PRESET",
    },
    {
        memberKind: "agent_principal",
        memberId: "user-agent-1",
        orgUnitId: "u-preset",
        displayName: "我的智能体",
        origin: "USER",
    },
    {
        memberKind: "human",
        memberId: "human-1",
        orgUnitId: "u-preset",
        displayName: "alice",
        origin: null,
    },
];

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
            return Promise.resolve(jsonResponse({ members: MEMBERS }));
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

describe("OrgUnitMemberList — 守卫系统预置标识（task-1909 ⑥）", () => {
    it.each([
        ["zh-Hans", "系统预置"],
        ["en", "System preset"],
    ] as const)("%s：只有 origin=SYSTEM_PRESET 的智能体带徽标", async (locale, label) => {
        i18n.global.locale.value = locale;
        const wrapper = await mountList();

        const badge = wrapper.find('[data-testid="org-member-preset-guard-1"]');
        expect(badge.exists(), "系统预置守卫缺徽标").toBe(true);
        expect(badge.text()).toBe(label);

        // 普通智能体（origin=USER）与人类成员（origin=null）都不带。
        expect(wrapper.find('[data-testid="org-member-preset-user-agent-1"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="org-member-preset-human-1"]').exists()).toBe(false);

        // 徽标与超管徽标正交：本夹具无超管绑定，超管徽标不出现。
        expect(wrapper.find('[data-testid="org-member-super-guard-1"]').exists()).toBe(false);

        wrapper.unmount();
    });

    it("origin 缺失（旧响应/投影失败）时不把智能体当成系统预置", async () => {
        vi.restoreAllMocks();
        vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
            const raw =
                typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
            const url = new URL(raw, "http://localhost");
            if (url.pathname.endsWith("/members")) {
                const row = { ...MEMBERS[0] } as Partial<ApiOrgUnitMember>;
                delete row.origin;
                return Promise.resolve(jsonResponse({ members: [row] }));
            }
            if (url.pathname.endsWith("/me/permissions")) {
                return Promise.resolve(jsonResponse({ instancePermissions: [], workspaces: [] }));
            }
            return Promise.resolve(jsonResponse({}));
        });

        const wrapper = await mountList();
        expect(wrapper.find('[data-testid="org-member-preset-guard-1"]').exists()).toBe(false);
        wrapper.unmount();
    });
});
