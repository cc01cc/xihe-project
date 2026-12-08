import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import type { RouteLocationNormalizedLoaded } from "vue-router";
import { i18n } from "../../../i18n";
import WorkspaceSecondaryNav from "../components/WorkspaceSecondaryNav.vue";

/**
 * 工作区二级导航 = **一行导航项**（task-190 建；**task-160 / S2a 收成一行、面包屑搬走**）。
 *
 * <p><b>task-160 之后本文件判什么</b>：</p>
 * <ol>
 *   <li>面包屑**已经不在这里**（它搬去了底部状态栏；断言面在
 *       `components/__tests__/WorkspaceStatusBar.spec.ts`）—— 这条防止「两边都渲染」或「两边都没有」；</li>
 *   <li>单行：根 `<nav>` 不带 `flex-wrap` / `justify-between`，且钉了 `h-8` 与 `shrink-0`
 *       （`h-8` = 8 × `--spacing` 4 = 32 px；`D-1842` 前曾是 28 px）；</li>
 *   <li>导航项仍是 `role="tab"` + `aria-selected`，但**不再带 `aria-current="page"`** ——
 *       一页只能有一个「当前页」，那个由状态栏面包屑末段持有。</li>
 * </ol>
 *
 * <p><b>task-297 的历史为什么还留在这</b>：当年 `trail.container` 是死字段（面包屑只渲染两段），
 * 判据是「中间段有没有渲染」。那段判据**跟着面包屑一起搬到了状态栏 spec**，不是被删掉 ——
 * 删掉等于让同一个缺陷在搬家后重新免疫。</p>
 */
const WORKSPACE_ID = "55555555-5555-4555-8555-555555555555";

const routeState = vi.hoisted(() => ({ routeName: "workspace" as string }));

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn<() => Promise<void>>(),
        replace: vi.fn<() => Promise<void>>(),
        beforeEach: vi.fn<() => void>(),
        afterEach: vi.fn<() => void>(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    RouterLink: { template: "<a><slot /></a>" },
    useRoute: () =>
        ({
            name: routeState.routeName,
            path: `/workbench/${WORKSPACE_ID}`,
            params: { workspaceId: WORKSPACE_ID },
            query: {},
        }) as unknown as RouteLocationNormalizedLoaded,
    useRouter: () => ({
        resolve: (to: { name?: string; params?: Record<string, string> }) => ({
            href:
                to.name === "workbench-workspace"
                    ? `/workbench/${String(to.params?.workspaceId ?? "")}`
                    : `/workbench/${String(to.params?.workspaceId ?? "")}/${String(to.name)}`,
            name: to.name,
        }),
        getRoutes: () => [
            {
                name: "workbench-workspace",
                meta: {
                    workspacePage: {
                        id: "overview",
                        labelKey: "workspaceNav.overview",
                        order: 10,
                    },
                },
            },
            {
                name: "workspace-environment",
                meta: {
                    workspacePage: {
                        id: "environment",
                        labelKey: "workspaceNav.environment",
                        order: 20,
                    },
                },
            },
        ],
    }),
}));

async function mountNav() {
    const wrapper = mount(WorkspaceSecondaryNav, {
        global: {
            plugins: [i18n],
            stubs: { RouterLink: { template: "<a><slot /></a>" } },
        },
    });
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    sessionStorage.clear();
    vi.clearAllMocks();
    routeState.routeName = "workspace-environment";
    localStorage.setItem("xihe-token", "test-token");
    localStorage.setItem("xihe-user", JSON.stringify({ id: "u1" }));
});

describe("WorkspaceSecondaryNav 单行化（task-160 / S2a）", () => {
    it("根 nav 是单行：无 flex-wrap / justify-between，且 h-8 + shrink-0", async () => {
        const wrapper = await mountNav();
        const nav = wrapper.find('[data-testid="workspace-secondary-nav"]');
        expect(nav.exists()).toBe(true);
        const cls = nav.classes();
        expect(cls).toContain("h-8");
        expect(cls).toContain("shrink-0");
        expect(cls).not.toContain("flex-wrap");
        expect(cls).not.toContain("justify-between");
        wrapper.unmount();
    });

    it("面包屑已经不在这里（搬去底部状态栏，面包屑断言在 WorkspaceStatusBar.spec.ts）", async () => {
        const wrapper = await mountNav();
        expect(wrapper.find('[data-testid="workspace-breadcrumb"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-breadcrumb-container"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("工作区页签只包含工作区层级页面；概览是正常一级页（无隐藏页签）", async () => {
        const wrapper = await mountNav();
        expect(wrapper.find('[data-testid="workspace-nav-workbench"]').exists()).toBe(false);

        const environment = wrapper.find('[data-testid="workspace-nav-environment"]');
        expect(environment.exists()).toBe(true);
        expect(environment.attributes("role")).toBe("tab");
        expect(environment.attributes("aria-selected")).toBe("true");
        expect(wrapper.find('[data-testid="workspace-nav-overview"]').exists()).toBe(true);
        expect(wrapper.findAll('[role="tab"]')).toHaveLength(2);

        expect(wrapper.findAll('[aria-current="page"]').length).toBe(0);
        wrapper.unmount();
    });

    it("导航项文案来自 i18n（不是裸 key）", async () => {
        const wrapper = await mountNav();
        const environment = wrapper.find('[data-testid="workspace-nav-environment"]');
        expect(environment.text()).toBe(i18n.global.t("workspaceNav.environment"));
        expect(environment.text()).not.toContain("workspaceNav.");
        wrapper.unmount();
    });
});

describe("WorkspaceSecondaryNav 溢出提示（390px）", () => {
    it("有右溢出时显示可聚焦的更多按钮与渐隐，滚动到底后撤下", async () => {
        const wrapper = await mountNav();
        const nav = wrapper.get('[data-testid="workspace-secondary-nav"]');
        Object.defineProperties(nav.element, {
            clientWidth: { configurable: true, value: 390 },
            scrollWidth: { configurable: true, value: 608 },
            scrollLeft: { configurable: true, value: 0, writable: true },
        });
        nav.element.dispatchEvent(new Event("scroll"));
        await flushPromises();

        const more = wrapper.get('[data-testid="workspace-secondary-nav-more"]');
        expect(more.element.tagName).toBe("BUTTON");
        expect(more.attributes("aria-label")).toBe(i18n.global.t("workspaceNav.scrollForward"));
        expect(wrapper.find('[data-testid="workspace-secondary-nav-fade-end"]').exists()).toBe(
            true,
        );

        nav.element.scrollLeft = 0;
        (more.element as HTMLElement).click();
        await flushPromises();
        expect(nav.element.scrollLeft).toBeGreaterThan(0);

        Object.defineProperty(nav.element, "scrollLeft", {
            configurable: true,
            value: 218,
        });
        nav.element.dispatchEvent(new Event("scroll"));
        await flushPromises();
        expect(wrapper.find('[data-testid="workspace-secondary-nav-more"]').exists()).toBe(false);
        wrapper.unmount();
    });
});

/**
 * task-1897 / 390px P1-8：只靠细箭头 + 横滚条不可发现。
 * 移动断点必须提供可聚焦的「更多页面」入口，当前页在菜单中可读，桌面 tablist 原样保留。
 */
describe("WorkspaceSecondaryNav 390px 更多页面（P1-8）", () => {
    async function mountMobileNav() {
        const original = window.matchMedia;
        window.matchMedia = ((query: string) => ({
            matches: query.includes("max-width: 767px"),
            media: query,
            onchange: null,
            addListener: vi.fn<() => void>(),
            removeListener: vi.fn<() => void>(),
            addEventListener: vi.fn<() => void>(),
            removeEventListener: vi.fn<() => void>(),
            dispatchEvent: vi.fn<() => boolean>(),
        })) as unknown as typeof window.matchMedia;
        const wrapper = await mountNav();
        return { wrapper, restore: () => (window.matchMedia = original) };
    }

    it("移动端提供可聚焦的更多页面触发器，当前页文案来自 active", async () => {
        const { wrapper, restore } = await mountMobileNav();
        const more = wrapper.get('[data-testid="workspace-secondary-nav-more-pages"]');
        expect(more.element.tagName).toBe("BUTTON");
        expect(more.attributes("aria-label")).toBe(i18n.global.t("workspaceNav.morePages"));
        expect(more.text()).toBe(i18n.global.t("workspaceNav.environment"));
        // 桌面窄箭头不再作为移动端唯一入口。
        expect(wrapper.find('[data-testid="workspace-secondary-nav-more"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="workspace-nav-environment"]').exists()).toBe(false);
        wrapper.unmount();
        restore();
    });

    it("更多页面菜单含全部工作区页，当前页带“当前”标记", async () => {
        const { wrapper, restore } = await mountMobileNav();
        await wrapper.get('[data-testid="workspace-secondary-nav-more-pages"]').trigger("click");
        await flushPromises();
        const items = wrapper.findAll('[data-testid^="workspace-secondary-nav-item-"]');
        expect(items.length).toBe(2);
        const current = items.find((item) => item.attributes("data-active") === "true");
        expect(current).toBeTruthy();
        expect(current?.attributes("aria-current")).toBe("page");
        expect(current?.text()).toContain(i18n.global.t("workspaceNav.currentPage"));
        expect(
            wrapper
                .get('[data-testid="workspace-secondary-nav-more-pages"]')
                .attributes("aria-expanded"),
        ).toBe("true");
        wrapper.unmount();
        restore();
    });
});
