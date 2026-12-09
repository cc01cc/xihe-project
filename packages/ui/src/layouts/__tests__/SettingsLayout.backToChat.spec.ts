import { describe, expect, it, vi } from "vitest";
import { nextTick } from "vue";
import { mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { i18n as sourceI18n } from "../../i18n";
import { createPinia } from "pinia";
import SettingsLayout from "../SettingsLayout.vue";

/**
 * task-156：设置页「← 返回聊天」只在移动端保留。
 * 判据：桌面（lg+）左 rail 已有「工作台」同动作（BackToChatButton 与之重复），
 * 移动端 rail 不渲染 ⇒ 页内按钮必须保留；实现用容器 `lg:hidden`，组件本身不动。
 */
const messages = {
    "zh-CN": {
        settings: {
            ia: {
                menuButton: "菜单",
                drawerTitle: "设置导航面板",
                closeMenu: "关闭",
                navMonitoring: "监控",
                navNetworkProxy: "网络代理",
                navData: "数据",
                navPresets: "授权预设与授权",
                navAudit: "审计日志",
                navConfigLocks: "配置锁定",
                navToolFaces: "工具分类",
                groupOps: "实例运维",
                groupSecurity: "安全与权限",
                groupMyResources: "我的资源",
                groupInstanceResources: "实例资源",
                backToUserLayer: "去用户层",
            },
            domainRag: "检索增强",
            authorizationOverview: {
                title: sourceI18n.global.t("settings.authorizationOverview.title"),
                explain: { actionClassExample: "read" },
            },
        },
        common: { loading: "加载中" },
    },
};

const i18n = createI18n({ legacy: false, locale: "zh-CN", messages });

/** task-63：路径要能按用例改（面包屑末段取 `settingsPageTitleKey(route.path)`）。 */
const routeState = vi.hoisted(() => ({
    path: "/settings/instance/rag",
    meta: {} as Record<string, unknown>,
}));

vi.mock("vue-router", () => ({
    useRoute: () => ({
        meta: routeState.meta,
        path: routeState.path,
        fullPath: routeState.path,
        query: {},
    }),
    useRouter: () => ({
        push: vi.fn<() => Promise<void>>(),
        replace: vi.fn<() => Promise<void>>(),
    }),
    // SettingsLayout → SettingsSidebar → stores/auth 会 import router/index.ts，
    // 该模块在导入期就调 createRouter / createWebHistory —— mock 必须给得起。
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
}));

function mountLayout() {
    return mount(SettingsLayout, {
        global: {
            // task-429：task-341（b14f0195b）给 SettingsLayout 加了 useAuthStore()（:29），
            // 需要 active Pinia。fresh store 无 token ⇒ hydrateWorkspace 早退（auth.ts:472），不发请求。
            plugins: [i18n, createPinia()],
            stubs: {
                SettingsSidebar: { template: '<div data-testid="settings-sidebar-stub" />' },
                SettingsLayerHeader: {
                    template: '<div data-testid="settings-layer-header-stub"><slot /></div>',
                },
                BackToChatButton: {
                    template: '<button data-testid="settings-back-to-chat" />',
                },
                RouterView: { template: '<div data-testid="router-view-stub" />' },
            },
        },
        attachTo: document.body,
    });
}

/**
 * task-63：面包屑末段 = **目的页页标题**，不是左栏入口名。
 *
 * <p>判据两例（卡面要求）：登记过的运维/安全页 ⇒ 渲染末段；未登记的路径 ⇒ 不渲染末段
 * （宁缺不猜，别把入口名或路径硬翻成一句人话）。`domain` 由布局算好后传给
 * `SettingsLayerHeader`，这里用能读取 props 的 stub 观察它 —— 不去断言子组件的 DOM 结构。</p>
 */
describe("SettingsLayout 面包屑末段取目的页页标题（task-63）", () => {
    function mountWithHeaderProbe() {
        return mount(SettingsLayout, {
            global: {
                plugins: [i18n, createPinia()],
                stubs: {
                    SettingsSidebar: { template: '<div data-testid="settings-sidebar-stub" />' },
                    SettingsLayerHeader: {
                        props: { layer: String, domain: String, trail: Array },
                        template:
                            '<div data-testid="settings-layer-header-stub">{{ domain ?? "" }}</div>',
                    },
                    BackToChatButton: { template: "<button />" },
                    RouterView: { template: '<div data-testid="router-view-stub" />' },
                },
            },
            attachTo: document.body,
        });
    }

    it("运维/安全页（授权总览）渲染页名末段", () => {
        routeState.path = "/settings/authorization-overview";
        routeState.meta = { settingsLayer: "instance" };
        const wrapper = mountWithHeaderProbe();
        expect(wrapper.get('[data-testid="settings-layer-header-stub"]').text()).toBe("授权总览");
        wrapper.unmount();
        routeState.path = "/settings/instance/rag";
        routeState.meta = {};
    });

    it("未登记的路径不渲染末段（空串，不猜）", () => {
        routeState.path = "/settings/not-registered-page";
        routeState.meta = { settingsLayer: "instance" };
        const wrapper = mountWithHeaderProbe();
        expect(wrapper.get('[data-testid="settings-layer-header-stub"]').text()).toBe("");
        wrapper.unmount();
        routeState.path = "/settings/instance/rag";
        routeState.meta = {};
    });
});

describe("SettingsLayout 返回聊天入口 (task-156)", () => {
    it("keeps the back-to-chat button only on mobile (container is lg:hidden)", () => {
        const wrapper = mountLayout();
        const button = wrapper.find('[data-testid="settings-back-to-chat"]');
        expect(button.exists()).toBe(true);
        // 外层容器就是控制可见性的那一层：桌面隐藏、移动端显示。
        expect(button.element.parentElement?.className ?? "").toContain("lg:hidden");
        wrapper.unmount();
    });
});

/**
 * task-510（G-08 + H-01）：移动抽屉必须是**真的 Sheet**（reka Dialog 原语），不是手搓 div。
 *
 * <p>修前那一段自己写了 `role="dialog" aria-modal="true" data-variant="sheet"` 和遮罩
 * `@click` —— **看起来像 vendor 件，却没有它的行为**：Esc 关不掉、Tab 焦点跑到背后正文，
 * 读屏/键盘用户在抽屉里没有出口（除了点遮罩）。判据不是"看起来对不对"，是这两条行为：
 * ① `Escape` ⇒ 抽屉消失；② 焦点进到抽屉内部（reka 打开时自动聚焦首个可聚焦元素）。</p>
 *
 * <p>为什么钉行为而不是钉 `import`：替换成 Sheet 只是手段。判据要能独立成立 ——
 * 将来有人把 Sheet 换成别的原语（如 Dialog），只要行为还在，这两条仍应通过。</p>
 */
describe("SettingsLayout 移动抽屉必须是真 Sheet（task-510）", () => {
    async function openDrawer() {
        const wrapper = mountLayout();
        await wrapper.get('[data-testid="settings-drawer-toggle"]').trigger("click");
        await nextTick();
        return wrapper;
    }

    it("Escape 关闭抽屉", async () => {
        const wrapper = await openDrawer();
        expect(wrapper.find('[data-testid="settings-drawer"]').exists()).toBe(true);

        document.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape", bubbles: true }));
        await nextTick();
        // reka 的 Presence 在关闭态要等一帧（退出动画）才卸载 ⇒ 用 rAF 推进，不用固定 sleep。
        // 一帧后再断言一次：确认是「卸载」而不是「留在关闭态」。
        await new Promise((resolve) => requestAnimationFrame(() => resolve(null)));
        await nextTick();

        expect(wrapper.find('[data-testid="settings-drawer"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("打开后焦点在抽屉内部（焦点陷阱生效）", async () => {
        const wrapper = await openDrawer();
        const drawer = wrapper.get('[data-testid="settings-drawer"]').element as HTMLElement;

        await nextTick();
        expect(drawer.contains(document.activeElement)).toBe(true);
        wrapper.unmount();
    });
});

/**
 * H-05（task-227 ⑨ 类）：移动端抽屉开关原先是手搓 `<button class="inline-flex min-h-[36px] …">`
 * —— 圆角/边框/hover 各写一遍，且没有 vendor 的焦点环。换 `Button` 后有两件事必须同时成立：
 * ① 它真的是 vendor 件（`data-slot="button"`）；② **触控热区没缩水** —— vendor `sm` 是 h-7
 * （28 px，4px 栅格；3.5px 栅格时代是 24.5 px），而这里原本刻意留了 36 px（`min-h-[36px]`）。
 * 少了那条覆盖类，热区会默默缩掉 8 px。
 */
describe("SettingsLayout 移动抽屉开关是 vendor Button（H-05）", () => {
    it("data-slot=button + outline，且触控热区仍是 36px", () => {
        const wrapper = mountLayout();
        const toggle = wrapper.get('[data-testid="settings-drawer-toggle"]');
        expect(toggle.attributes("data-slot")).toBe("button");
        expect(toggle.attributes("data-variant")).toBe("outline");
        expect(toggle.classes()).toContain("min-h-[36px]");
        // 图标对读屏无意义（同一按钮的文字已经说了「菜单」）
        expect(toggle.get("svg").attributes("aria-hidden")).toBe("true");
        wrapper.unmount();
    });
});
