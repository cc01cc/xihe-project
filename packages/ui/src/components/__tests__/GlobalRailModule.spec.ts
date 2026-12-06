import { describe, expect, it, vi } from "vitest";
import { computed, defineComponent, h, ref } from "vue";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { provideSidebarContext } from "../ui/sidebar/utils";
import { TooltipProvider } from "../ui/tooltip";
import GlobalRailModule from "../sidebar/GlobalRailModule.vue";
import { globalModule } from "../../lib/globalModules";
// 菜单项的 labelKey 来自 SSOT（`settingsIa` 的资源矩阵）⇒ 必须用**真 locale**，
// 局部 messages 夹具会漏掉一半键、让渲染结果里出现裸键（task-93/task-105 的探针就是这么抓的）。
import { i18n } from "../../i18n";
import { useAuthStore } from "../../stores/auth";
import { useSecurityNotices } from "../../features/notifications/useSecurityNotices";
import { request } from "../../composables/api";
import type * as apiModule from "../../composables/api";

vi.mock("../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: vi.fn<typeof request>(),
    };
});

const requestMock = vi.mocked(request);

/**
 * task-259：**折叠态指针不再打开二级菜单**（回退 `83b4fd213`），菜单本体与点击/键盘通道保留。
 *
 * <p>为什么分两层判据：<b>组件层</b>证明「指针没有被接进打开通道」（`pointerenter` 不产生
 * `update:open`），<b>e2e 层</b>（`e2e/mock/global-rail-dual-state.spec.ts`）证明真实指针停 900ms
 * 菜单不出现。组件层能抓「有人把 handler 加回来」，抓不到浏览器合成事件的实际时序；e2e 反之。
 * 两层缺一层就会出现「删了菜单却说是删了通道」这类误判。</p>
 *
 * <p>顺带钉住<b>正例</b>（chevron 点击仍能开）：只删不验会把「删掉一条通道」做成「删掉整个菜单」，
 * 而后者不是本卡要的（`D-896 ③` 的可达性要求 —— 点击与键盘必须同样能开 —— 仍然成立）。</p>
 *
 * <p>挂载壳的由来：`SidebarMenuButton` 在 setup 里直接 `useSidebar()`（reka `createContext`
 * 无 fallback）⇒ 单独挂载必须自带 context，产品里由 `GlobalRail` 的 `SidebarProvider` 提供。
 * 这里复刻最小壳（同 `SettingsResourceNav.spec.ts` 的手法），**不挂第二个 `SidebarProvider`**
 * —— 它自带 document 级 ⌘B 监听与 `16rem` 宽度副作用。</p>
 */
const resources = globalModule("resources");

function mountNotificationModule() {
    const Host = defineComponent({
        setup() {
            const sidebarOpen = ref(false);
            provideSidebarContext({
                state: computed(() => (sidebarOpen.value ? "expanded" : "collapsed")),
                open: sidebarOpen,
                setOpen: (value: boolean) => {
                    sidebarOpen.value = value;
                },
                isMobile: ref(false),
                openMobile: ref(false),
                setOpenMobile: () => {},
                toggleSidebar: () => {
                    sidebarOpen.value = !sidebarOpen.value;
                },
            });
            return () =>
                h(TooltipProvider, { delayDuration: 0 }, () => [
                    h(GlobalRailModule, {
                        module: globalModule("notifications"),
                        active: false,
                    }),
                ]);
        },
    });
    return mount(Host, { global: { plugins: [i18n] }, attachTo: document.body });
}

function mountModule(open = false, expanded = false) {
    const Host = defineComponent({
        setup() {
            const sidebarOpen = ref(expanded);
            provideSidebarContext({
                state: computed(() => (sidebarOpen.value ? "expanded" : "collapsed")),
                open: sidebarOpen,
                setOpen: (value: boolean) => {
                    sidebarOpen.value = value;
                },
                isMobile: ref(false),
                openMobile: ref(false),
                setOpenMobile: () => {},
                toggleSidebar: () => {
                    sidebarOpen.value = !sidebarOpen.value;
                },
            });
            return () =>
                h(TooltipProvider, { delayDuration: 0 }, () => [
                    h(GlobalRailModule, {
                        module: resources,
                        open,
                        activePath: "/resources/credentials",
                        active: true,
                    }),
                ]);
        },
    });
    return mount(Host, { global: { plugins: [i18n] }, attachTo: document.body });
}

beforeEach(() => {
    setActivePinia(createPinia());
    useAuthStore().$patch({ token: "token", user: { id: "user-a" } as never });
    useSecurityNotices().dispose();
    requestMock.mockResolvedValue({ items: [], unreadCount: 0, nextCursor: null });
    localStorage.clear();
    // reka 的 `TooltipContent` 走 `PopperContent`，挂载时 `useSize()` 直接 `new ResizeObserver`
    // ⇒ jsdom 没有它就抛 `ReferenceError`（不是断言失败，而是 unhandled rejection）。
    // 同仓既有约定见 `SettingsCommandPalette.spec.ts:beforeEach`（`vi.stubGlobal` 空实现）。
    vi.stubGlobal(
        "ResizeObserver",
        class {
            observe() {}
            unobserve() {}
            disconnect() {}
        },
    );
});

describe("GlobalRailModule（task-1443：单一直接入口）", () => {
    it("notifications 模块共用安全通知读模型并渲染服务端未读徽标", async () => {
        requestMock.mockResolvedValueOnce({
            items: [],
            unreadCount: 2,
            nextCursor: null,
        });
        await useSecurityNotices().reload();

        const wrapper = mountNotificationModule();
        await flushPromises();
        const badge = wrapper.find('[data-testid="global-rail-notifications-badge"]');
        expect(badge.exists()).toBe(true);
        expect(badge.text()).toBe("2");
        expect(wrapper.findAll("button")).toHaveLength(1);
        wrapper.unmount();
    });

    it("折叠态不渲染二级菜单触发器或菜单内容", async () => {
        const wrapper = mountModule();
        await flushPromises();
        expect(wrapper.find('[data-testid="global-rail-menu-resources"]').exists()).toBe(false);
        expect(wrapper.findAll('[data-testid^="global-rail-menu-content-"]')).toHaveLength(0);
        expect(wrapper.findAll('[data-testid^="global-rail-menu-item-"]')).toHaveLength(0);
        wrapper.unmount();
    });

    it("点击模块按钮直接发出 navigate(module.path)", async () => {
        const wrapper = mountModule();
        await flushPromises();
        const moduleButton = wrapper.get('[data-testid="global-rail-module-resources"]');
        expect(moduleButton.element.tagName).toBe("BUTTON");
        // task-10 / batch-3（触控，裁定 D）：命中盒必须 ≥24×24 —— 本仓 `--spacing` 4px
        // ⇒ 7 步 = 28px（当时 3.5px 栅格 24.5；原 `size-5` 当时 17.5、今天 20）。
        // 折叠态的「焦点现形」由 scoped CSS 承担
        // （撤销 sr-only 的 clip/overflow，但保持 absolute），jsdom 不求值 CSS ⇒ 这里只钉类名钩子。
        expect(moduleButton.classes()).toEqual(expect.arrayContaining(["min-w-0"]));
        await moduleButton.trigger("click");
        expect(wrapper.findComponent(GlobalRailModule).emitted("navigate")).toEqual([
            [resources.path],
        ]);
        wrapper.unmount();
    });

    it("模块行只渲染一个直接导航按钮，不把 globalModules.items 投影成二级菜单", async () => {
        const wrapper = mountModule(true);
        await flushPromises();
        expect(wrapper.get('[data-testid="global-rail-module-resources"]').text()).toContain(
            "资源",
        );
        expect(wrapper.findAll("button")).toHaveLength(1);
        expect(wrapper.find('[role="menu"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("模块按钮不排除出可达性树（键盘可直接导航）", async () => {
        const wrapper = mountModule();
        const trigger = wrapper.get('[data-testid="global-rail-module-resources"]');
        // 排除出可达性树靠的是 aria-hidden / disabled / tabindex=-1 —— 三者都不得出现。
        expect(trigger.attributes("aria-hidden")).toBeUndefined();
        expect(trigger.attributes("disabled")).toBeUndefined();
        expect(trigger.attributes("tabindex")).toBeUndefined();
        expect(trigger.attributes("aria-label")).toBe("资源");
        wrapper.unmount();
    });

    it("模块按钮用 token 焦点环，不依赖背景填充（P1-07）", async () => {
        const wrapper = mountModule();
        const button = wrapper.get('[data-testid="global-rail-module-resources"]');

        expect(button.classes()).toEqual(
            expect.arrayContaining([
                "focus-visible:outline-2",
                "focus-visible:outline-offset-2",
                "focus-visible:outline-sidebar-ring",
            ]),
        );
        wrapper.unmount();
    });

    /**
     * task-1121（940 走查 F2）：F2 的根因是「能力有、链路未接」——`SidebarMenuButton` 早已带
     * `tooltip` prop（`SidebarMenuButton.vue:16`，且 `:hidden="state !== 'collapsed' || isMobile"`
     * 只在折叠态非移动端显示），但 `GlobalRailModule` 从没传过它 ⇒ 鼠标用户看不出图标含义。
     *
     * <p>判据必须两态同时验（只验折叠态会把「永远显示」也判绿，而那正好是 `title=` 的错误形态）：
     * <b>折叠态</b>悬停 ⇒ 浮层出现且文本 = 与 `aria-label` 同源的模块标签；<b>展开态</b>同一个悬停
     * ⇒ 浮层仍在 DOM 但带 `hidden`（等价不可见）。两种状态一起判，才排得掉「展开态也弹」。</p>
     *
     * <p>载体是 vendor 的 `SidebarMenuButton` + `TooltipContent`，内容走 `TooltipPortal` 挂到
     * `document.body` ⇒ 断言必须查 `document`，`wrapper.find` 查不到（这是本卡的反例之一）。</p>
     */
    it("F2：折叠态悬停出 tooltip 文本，展开态 tooltip 隐藏（同一悬停动作两态对照）", async () => {
        const collapsed = mountModule();
        await flushPromises();
        const collapsedButton = collapsed.get('[data-testid="global-rail-module-resources"]');
        await collapsedButton.trigger("pointermove", { pointerType: "mouse" });
        // `delayDuration=0` 仍然走 `useTimeoutFn` ⇒ 是一次真实宏任务，`flushPromises` 只推微任务，
        // 光等它读到的是改前状态（`data-state=closed`）。用显式 timer 等，不用固定 sleep 掩盖。
        await new Promise((resolve) => setTimeout(resolve, 0));
        await flushPromises();
        const collapsedTip = document.querySelector('[data-slot="tooltip-content"]');
        expect(collapsedTip).not.toBeNull();
        expect(document.querySelectorAll('[data-slot="tooltip-content"]')).toHaveLength(1);
        // 文本与可访问名同源（`module.labelKey`），不新增 i18n 键。
        expect(collapsedButton.attributes("aria-label")).toBe("资源");
        // reka 在浮层里额外放一个 `role="tooltip"` 的 sr-only 副本（`aria-describedby` 指向它）
        // ⇒ `textContent` 是两份「资源」。只量**可见文本节点**与那份副本，两者都必须同源。
        const visibleText = Array.from((collapsedTip as HTMLElement).childNodes)
            .filter((node) => node.nodeType === Node.TEXT_NODE)
            .map((node) => node.textContent?.trim() ?? "")
            .join("");
        expect(visibleText).toBe("资源");
        expect(
            (collapsedTip as HTMLElement).querySelector('[role="tooltip"]')?.textContent?.trim(),
        ).toBe("资源");
        expect((collapsedTip as HTMLElement).hasAttribute("hidden")).toBe(false);
        collapsed.unmount();

        const expanded = mountModule(false, true);
        await flushPromises();
        const expandedButton = expanded.get('[data-testid="global-rail-module-resources"]');
        await expandedButton.trigger("pointermove", { pointerType: "mouse" });
        await new Promise((resolve) => setTimeout(resolve, 0));
        await flushPromises();
        const expandedTip = document.querySelector('[data-slot="tooltip-content"]');
        expect(expandedTip).not.toBeNull();
        // 展开态：label 已在行内可见，浮层必须不可见（`hidden`），不是「也弹一份」。
        expect((expandedTip as HTMLElement).hasAttribute("hidden")).toBe(true);
        expanded.unmount();
    });
});
