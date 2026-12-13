/**
 * 实例绑定：**同一棵组件树里多处读同一资源只发一次请求**。
 *
 * <p>护栏（`useOrgMemberGuards`）与成员抽屉权限包段（`OrgMemberAccessSection`）读的都是
 * `GET /bindings?scope=instance`，此前各拉一遍。判据只有一条：请求计数 —— 两处都挂上后，
 * 该端点恰好 1 次；且读不到绑定前必须 fail-closed。</p>
 *
 * <p>单测的 `src/tests/setup.ts` 是**逐 mount** 新建 QueryClient（避免用例间串缓存），
 * 所以这条判据必须在一棵组件树内验证；跨 mount 复用是生产行为（一个 app 一个 client）。</p>
 */
import { defineComponent, h } from "vue";
import { mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { i18n } from "../../../i18n";
import { createQueryClient } from "../../../lib/queryClient";
import { fetchPresets, rbacQueryKeys } from "../../../composables/queries/rbacQueries";
import { useOrgMemberGuards } from "../composables/useOrgMemberGuards";
import type { useAuthStore } from "../../../stores/auth";

const BINDINGS_PATH = "/api/v1/bindings?scope=instance";
const PRESETS_PATH = "/api/v1/presets";

const AUTH_STUB = {
    user: { id: "u-self" },
    isInstanceSuper: false,
    selfPermissionsStatus: "ready",
    canManageRoles: true,
    hasInstanceAtom: () => true,
    ensureSelfPermissions: async () => true,
} as unknown as ReturnType<typeof useAuthStore>;

/** 线格式（`ApiPresetBindingWireRow`）：`roleId` 在线上叫 `presetId`。 */
const SUPER_ADMIN_BINDING = {
    id: "b-1",
    subjectType: "user",
    subjectId: "u-super",
    presetId: "r-super",
    roleName: "SUPER_ADMIN",
    grantedBy: null,
    grantedAt: null,
};

let calls: string[] = [];

function mockFetch() {
    calls = [];
    vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
        const raw =
            typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
        const url = new URL(raw, "http://localhost");
        calls.push(url.pathname + url.search);
        const body =
            url.pathname === PRESETS_PATH
                ? { presets: [{ id: "r-1", name: "reader", displayName: "读者", atoms: [] }] }
                : {
                      scopeType: "INSTANCE",
                      scopeId: null,
                      bindings: [SUPER_ADMIN_BINDING],
                  };
        return Promise.resolve(
            new Response(JSON.stringify(body), {
                status: 200,
                headers: { "content-type": "application/json" },
            }),
        );
    });
}

/** 一处读者：只挂护栏，不渲染 UI。 */
const Reader = defineComponent({
    setup(_props, { expose }) {
        const guards = useOrgMemberGuards({ auth: AUTH_STUB });
        expose({ guards });
        return () => h("div");
    },
});

const Page = defineComponent({
    setup() {
        return () => h("div", [h(Reader), h(Reader)]);
    },
});

describe("实例绑定读面：多处挂载只取一次", () => {
    beforeEach(() => {
        mockFetch();
    });

    it("同树两处读者只发 1 个 GET /bindings?scope=instance", async () => {
        const wrapper = mount(Page, { global: { plugins: [i18n] } });
        await vi.waitFor(() =>
            expect(calls.filter((path) => path === BINDINGS_PATH).length).toBeGreaterThan(0),
        );
        expect(calls.filter((path) => path === BINDINGS_PATH)).toHaveLength(1);
        wrapper.unmount();
    });

    it("读不到绑定前 fail-closed：不算「已知不是超管」", async () => {
        const probe = mount(Reader, { global: { plugins: [i18n] } });
        const guards = (probe.vm as unknown as { guards: ReturnType<typeof useOrgMemberGuards> })
            .guards;
        const member = { memberId: "u-super", memberKind: "human" } as never;

        // 未就绪时「是不是超管」是未知 ⇒ 移出必须给「无法确认」的原因，而不是放行。
        expect(guards.removeReason(member)).toBe(i18n.global.t("orgMembers.guardSuperUnknown"));
        await vi.waitFor(() =>
            expect(guards.removeReason(member)).toBe(i18n.global.t("orgMembers.guardSuperAdmin")),
        );
        probe.unmount();
    });
});

describe("角色预设目录：跨面板共用一份缓存", () => {
    it("两处并发读只发 1 个 GET /presets", async () => {
        mockFetch();
        const client = createQueryClient();
        const options = {
            queryKey: rbacQueryKeys.presets(),
            queryFn: fetchPresets,
        };

        const [first, second] = await Promise.all([client.query(options), client.query(options)]);

        expect(calls.filter((path) => path === PRESETS_PATH)).toHaveLength(1);
        expect(first).toEqual(second);
    });
});
