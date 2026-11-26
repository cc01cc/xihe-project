/**
 * task-1133 要求 4（F5）：未选单元时 6 个写操作按钮的禁用原因必须**可感知**。
 *
 * <p>修前读数（940 B 段真机 + `probe-baseline.mjs`）：`disabled=6 withHoverCarrier=6
 * persistentHint=false` —— 只有 `title`，不悬停读不到。修后判据：</p>
 * ① 常驻可见提示存在且文案点明「才能…」；
 * ② 6 个禁用按钮都通过 `aria-describedby` 指向该提示（读屏可读）；
 * ③ 选中单元后提示与关联消失（不制造过期说明）。
 */
import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import OrgUnitWritePanel from "../components/OrgUnitWritePanel.vue";

const UNIT = { id: "u-root", name: "研发部", parentId: null, depth: 0, hasChildren: false };

const ACTION_TESTIDS = [
    "org-write-new-unit",
    "org-write-rename",
    "org-write-move",
    "org-write-add-member",
    "org-write-remove-member",
    "org-write-change-role",
];

async function mountPanel(unit: typeof UNIT | null) {
    vi.spyOn(globalThis, "fetch").mockImplementation(() =>
        Promise.resolve(
            new Response(JSON.stringify([]), {
                status: 200,
                headers: { "content-type": "application/json" },
            }),
        ),
    );
    const wrapper = mount(OrgUnitWritePanel, {
        props: { unit },
        global: { plugins: [i18n] },
    });
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    sessionStorage.clear();
    vi.restoreAllMocks();
});

describe("task-1133 F5 禁用原因可感知", () => {
    it("未选单元：常驻提示在屏 + 6 个禁用按钮均 aria-describedby 关联", async () => {
        const wrapper = await mountPanel(null);
        const hint = wrapper.get('[data-testid="org-write-needs-selection"]');
        expect(hint.isVisible()).toBe(true);
        expect(hint.text()).toContain("才能新建子单元");
        expect(hint.attributes("id")).toBe("org-write-needs-selection");

        expect(wrapper.findAll('[data-testid^="org-write-"]').length).toBeGreaterThanOrEqual(6);
        for (const testid of ACTION_TESTIDS) {
            const button = wrapper.get(`[data-testid="${testid}"]`);
            expect(button.attributes("disabled")).toBeDefined();
            expect(button.attributes("aria-describedby")).toBe("org-write-needs-selection");
        }
    });

    it("已选单元：提示与关联一起消失", async () => {
        const wrapper = await mountPanel(UNIT);
        expect(wrapper.find('[data-testid="org-write-needs-selection"]').exists()).toBe(false);
        for (const testid of ACTION_TESTIDS) {
            const button = wrapper.get(`[data-testid="${testid}"]`);
            expect(button.attributes("disabled")).toBeUndefined();
            expect(button.attributes("aria-describedby")).toBeUndefined();
        }
    });
});
