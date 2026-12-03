import { mount } from "@vue/test-utils";
import { computed, defineComponent, h, ref } from "vue";
import { createI18n } from "vue-i18n";
import { provideSidebarContext } from "@/components/ui/sidebar/utils";
import { resourceGroups } from "../../../lib/settingsIa";
import SettingsResourceNav from "../SettingsResourceNav.vue";

/**
 * PLAN-0772 M2：资源模块左栏（`/resources/*`，5 资源条目）。
 *
 * <p>原用例（PLAN-0752 T4.0/T4.1）锁的是「设置区左栏的两层资源组」；资源搬家后同一份组件
 * 被 `ResourcesLayout` 复用、数据源换成 `resourceGroups()`，锁的三件事不变：</p>
 * ①后端缺口项**必须留在列表里**（D7：留位标缺口，不隐藏）
 * ②缺口项**不可点**（task-156 / P0-N-09：不是 button），说明走组级 hint + title
 * ③有后端承载的项是真链接，且路径一律 `/resources/<id>`（层进 `?layer=`，不进路径段）
 */
const messages = {
    "zh-CN": {
        // task-96：`nameAgents` 随资源区智能体页一起删（夹具不再替过期文案背书）。
        resources: { navGroup: "资源", navGroupTools: "工具" },
        settings: {
            ia: {
                resourceCredentials: "凭据",
                resourceMcp: "MCP 服务器",
                resourceSkills: "技能",
                resourceAgents: "平台智能体",
                resourceKnowledge: "知识库",
                // task-509（T-02）：徽标只说「暂不可用」，缺口编号不进用户可见文本。
                backendGapBadgeGeneric: "暂不可用",
                backendGapHint: "灰显条目暂不可用，悬停查看原因。",
                gapNoteKnowledge: "知识库目前只能按工作区访问：控制面没有可管理的知识库实体。",
            },
        },
    },
};

const i18n = createI18n({ legacy: false, locale: "zh-CN", messages });

const pushed = vi.fn<(to: unknown) => void>();
vi.mock("vue-router", () => ({
    useRouter: () => ({ push: pushed }),
    RouterLink: {
        props: { to: { type: [String, Object], required: false, default: "" } },
        template: "<a :data-to='String(to)'><slot /></a>",
    },
}));

function mountNav() {
    // PLAN-0762 T3.1：资源组现在用 `SidebarMenuButton`（setup 里就 `useSidebar()`，
    // reka `createContext` 无 fallback）⇒ 单独挂载必须自带 context。产品里由
    // `ResourcesLayout` / `SettingsLayout` 的 vendored SidebarProvider 提供，这里复刻最小壳。
    const Host = defineComponent({
        setup() {
            const open = ref(true);
            provideSidebarContext({
                state: computed(() => (open.value ? "expanded" : "collapsed")),
                open,
                setOpen: (value: boolean) => {
                    open.value = value;
                },
                isMobile: ref(false),
                openMobile: ref(false),
                setOpenMobile: () => {},
                toggleSidebar: () => {
                    open.value = !open.value;
                },
            });
            return () =>
                h(SettingsResourceNav, {
                    groupLabelKey: "resources.navGroup",
                    items: resourceGroups(),
                });
        },
    });
    return mount(Host, {
        global: {
            plugins: [i18n],
            stubs: {
                RouterLink: {
                    props: { to: { type: [String, Object], required: false, default: "" } },
                    template: '<a :data-to="String(to)"><slot /></a>',
                },
            },
        },
        attachTo: document.body,
    });
}

describe("SettingsResourceNav（资源模块左栏）", () => {
    it("keeps the gap entry visible, badges it, and links to its explanation", () => {
        const wrapper = mountNav();
        const gap = wrapper.find('[data-testid="settings-nav-resource-knowledge"]');
        expect(gap.exists()).toBe(true);
        expect(gap.element.tagName).toBe("A");
        expect(gap.attributes("data-gap-codes")).toBe("G3");
        expect(gap.attributes("data-to")).toBe("/resources/knowledge");
        expect(gap.text()).toContain("知识库");
        // task-509（T-02）：徽标文案不再带缺口编号 —— 编号只留在 `data-gap-codes`（上行已钉）。
        expect(gap.text()).toContain("暂不可用");
        expect(gap.text()).not.toMatch(/\bG\d\b/);
        wrapper.unmount();
    });

    // task-96：资源由 5 → 4（智能体撤出资源区）⇒ 真链接由 4 → 3，计数徽标由 5 → 4。
    it("routes all four registered resources, including the gap explanation", () => {
        const wrapper = mountNav();
        const real = wrapper.findAll('[data-testid^="settings-nav-resource-"]').filter((node) => {
            const id = node.attributes("data-testid") ?? "";
            return id !== "settings-nav-resource-group";
        });
        expect(real.map((node) => node.attributes("data-testid"))).toEqual([
            "settings-nav-resource-mcp",
            "settings-nav-resource-credentials",
            "settings-nav-resource-skills",
            "settings-nav-resource-knowledge",
        ]);
        // 路径形态的判据在 `settingsIa.spec` 里（`resourceGroups()` 的 path 与 `resourcePath()` 同源）：
        // 这里只锁「哪几条是真链接」，不复制第二份路径字面量（复制就会漂）。
        expect(real.map((node) => node.text())).toEqual([
            "MCP 服务器",
            "凭据",
            "技能",
            "知识库暂不可用",
        ]);
        // task-293：组标签的条目计数与 `resourceGroups()` 实际条数一致
        // （工具 1 + 资源 3 = 4；资源组内四条都能点，其中知识库带缺口标记）。
        const counts = wrapper.findAll('[data-testid^="resources-nav-count-"]');
        expect(counts.map((node) => node.text())).toEqual(["1", "3"]);
        expect(counts.reduce((sum, node) => sum + Number(node.text()), 0)).toBe(4);
        wrapper.unmount();
    });

    it("makes the gap explanation reachable and keeps its explanation visible", async () => {
        const wrapper = mountNav();
        pushed.mockClear();
        const gap = wrapper.find('[data-testid="settings-nav-resource-knowledge"]');
        await gap.trigger("click");

        expect(document.querySelector('[data-testid="settings-gap-dialog-knowledge"]')).toBeNull();
        expect(pushed).not.toHaveBeenCalled();
        expect(gap.element.tagName).toBe("A");
        expect(gap.attributes("data-to")).toBe("/resources/knowledge");
        expect(gap.attributes("aria-disabled")).toBeUndefined();
        // 仍保留组级可见 hint 与 title：可点进解释页不等于把缺口伪装成可用。
        expect(wrapper.find('[data-testid="settings-nav-gap-hint"]').text()).toContain(
            "灰显条目暂不可用",
        );
        const title = gap.attributes("title") ?? "";
        // task-509（T-07）：title 是悬停可见文本 ⇒ 同样不许带内部编号与表名列名。
        expect(title).toContain("暂不可用");
        expect(title).toContain("知识库目前只能按工作区访问");
        expect(title).not.toMatch(/\bG\d\b/);
        expect(title).not.toMatch(/[a-z][a-z0-9]*_[a-z0-9_]+/);
        wrapper.unmount();
    });
});
