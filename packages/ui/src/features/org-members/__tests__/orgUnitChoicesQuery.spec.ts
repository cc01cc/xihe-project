/**
 * Vue Query 试点（189 卡）：组织单元清单的缓存与失效闭环。
 *
 * <p>判据是**请求计数**，不看 DOM —— 与 `useOrgUnitTree.spec.ts` 同口径：</p>
 *
 * <ol>
 *   <li>首次拉清单：根 1 次 + 有子节点的 1 次 = 2 个 GET；</li>
 *   <li>再次打开面板（不强制）：**0** 个 GET（缓存命中，这正是原手写状态机做不到的）；</li>
 *   <li>强制刷新：重走一次树（2 个 GET）；</li>
 *   <li>写路径失效（`invalidateQueries`）之后：下一次按需加载重新取（缓存不再是脏的）。</li>
 * </ol>
 *
 * <p>为什么不用组件快照判：缓存行为发生在「有没有发请求」这一层，渲染断言看不出来 ——
 * 而这一层正是本次迁移要保住的产品性质。</p>
 */
import { defineComponent, h, ref } from "vue";
import { mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { i18n } from "../../../i18n";
import { useOrgMemberTable } from "../composables/useOrgMemberTable";
import { orgUnitQueryKeys } from "../orgMemberQueries";
import { useQueryClient } from "@tanstack/vue-query";

const ROOT = { id: "u-root", name: "研发部", parentId: null, depth: 0, hasChildren: true };
const CHILD = { id: "u-child", name: "平台组", parentId: "u-root", depth: 1, hasChildren: false };

let calls: string[] = [];

/** 按 URL 分发：`/org-units` 给根，`?parentId=u-root` 给子节点。 */
function mockFetch() {
    calls = [];
    vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
        const raw =
            typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
        const url = new URL(raw, "http://localhost");
        calls.push(url.pathname + url.search);
        const nodes = url.searchParams.get("parentId") === "u-root" ? [CHILD] : [ROOT];
        return Promise.resolve(
            new Response(JSON.stringify({ nodes }), {
                status: 200,
                headers: { "content-type": "application/json" },
            }),
        );
    });
}

/** 探针：把 composable 的清单接口原样暴露给断言，不渲染任何 UI。 */
const Probe = defineComponent({
    setup(_props, { expose }) {
        // `useQueryClient()` 只能在 setup 里调（injection context），不能塞进暴露出去的回调里。
        const queryClient = useQueryClient();
        const table = useOrgMemberTable({
            members: ref([]),
            unit: ref(null),
            onReload: () => undefined,
        });
        expose({
            loadUnitChoices: table.loadUnitChoices,
            unitChoices: table.unitChoices,
            unitChoicesState: table.unitChoicesState,
            invalidate: () => queryClient.invalidateQueries({ queryKey: orgUnitQueryKeys.all }),
        });
        return () => h("div");
    },
});

async function settle(): Promise<void> {
    await vi.waitFor(() => expect(calls.length).toBeGreaterThan(0));
}

describe("组织单元清单：useQuery 缓存与写后失效", () => {
    beforeEach(() => {
        mockFetch();
    });

    it("首次加载走一次树，命中缓存后不再发请求", async () => {
        const wrapper = mount(Probe, { global: { plugins: [i18n] } });
        const vm = wrapper.vm as unknown as {
            loadUnitChoices: (force?: boolean) => Promise<void>;
            unitChoices: Array<{ id: string; depth: number }>;
            unitChoicesState: string;
        };

        void vm.loadUnitChoices();
        await settle();
        await vi.waitFor(() => expect(vm.unitChoicesState).toBe("ready"));

        expect(calls).toEqual(["/api/v1/org-units", "/api/v1/org-units?parentId=u-root"]);
        expect(vm.unitChoices.map((choice) => [choice.id, choice.depth])).toEqual([
            ["u-root", 0],
            ["u-child", 1],
        ]);

        const before = calls.length;
        await vm.loadUnitChoices();
        expect(calls.length).toBe(before);
    });

    it("强制刷新重走树；失效之后按需加载会重新取", async () => {
        const wrapper = mount(Probe, { global: { plugins: [i18n] } });
        const vm = wrapper.vm as unknown as {
            loadUnitChoices: (force?: boolean) => Promise<void>;
            unitChoicesState: string;
            invalidate: () => Promise<void>;
        };

        void vm.loadUnitChoices();
        await settle();
        await vi.waitFor(() => expect(vm.unitChoicesState).toBe("ready"));

        const afterFirst = calls.length;
        await vm.loadUnitChoices(true);
        expect(calls.length).toBe(afterFirst + 2);

        // 失效会让**活动中的** query 立刻重取：这正是写路径要的「刷新」，不用调用点自己再走一次树。
        await vm.invalidate();
        await vi.waitFor(() => expect(calls.length).toBe(afterFirst + 4));

        // 刚重取完就是新鲜的：按需加载不再发请求。
        const afterInvalidate = calls.length;
        await vm.loadUnitChoices();
        expect(calls.length).toBe(afterInvalidate);
    });
});
