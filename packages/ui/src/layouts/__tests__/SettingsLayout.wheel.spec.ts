/**
 * task-1451：设置页的滚动所有权属于文档，左栏与内容列都不再各自截获滚轮。
 *
 * <p>task-1405 C5 的「左栏转发给内容列」已随内容列滚动容器一起退场。本文件保留在
 * 同一路径，防止有人用 `overflow-y-auto` + wheel handler 把第二套滚动模型装回来。</p>
 */
import { describe, expect, it, vi } from "vitest";
import { mount } from "@vue/test-utils";
import { createPinia } from "pinia";
import { i18n as appI18n } from "../../i18n";
import SettingsLayout from "../SettingsLayout.vue";

vi.mock("vue-router", () => ({
    useRoute: () => ({
        meta: {},
        path: "/settings/instance/rag",
        fullPath: "/settings/instance/rag",
        query: {},
    }),
    useRouter: () => ({
        push: vi.fn<() => Promise<void>>(),
        replace: vi.fn<() => Promise<void>>(),
    }),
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
            plugins: [appI18n, createPinia()],
            stubs: {
                SettingsSidebar: { template: '<div data-testid="settings-sidebar-stub" />' },
                SettingsLayerHeader: {
                    template: '<div data-testid="settings-layer-header-stub"><slot /></div>',
                },
                BackToChatButton: { template: "<button />" },
                RouterView: { template: "<div />" },
            },
        },
    });
}

function makeScrollable(main: HTMLElement) {
    Object.defineProperty(main, "scrollHeight", { value: 1000, configurable: true });
    Object.defineProperty(main, "clientHeight", { value: 100, configurable: true });
    main.scrollTop = 0;
}

describe("SettingsLayout · 滚轮作用域（task-1405 C5）", () => {
    it("滚轮在左侧导航上时不被布局截获，也不会改写内容列 scrollTop", () => {
        const wrapper = mountLayout();
        const main = wrapper.get<HTMLElement>("main#main-content").element;
        makeScrollable(main);
        const sidebar = wrapper.get('[data-testid="settings-sidebar-scope"]').element;
        const event = new WheelEvent("wheel", {
            deltaY: 120,
            bubbles: true,
            cancelable: true,
        });
        sidebar.dispatchEvent(event);

        expect(event.bubbles).toBe(true);
        expect(event.defaultPrevented).toBe(false);
        expect(main.scrollTop).toBe(0);
    });

    it("内容列不再是独立滚动容器：布局不改写它的 scrollTop", () => {
        const wrapper = mountLayout();
        const main = wrapper.get<HTMLElement>("main#main-content").element;
        makeScrollable(main);
        main.dispatchEvent(new WheelEvent("wheel", { deltaY: 120, bubbles: true }));
        expect(main.scrollTop).toBe(0);
    });

    it("内容列不声明 overflow-y-auto，滚动交给文档", () => {
        const wrapper = mountLayout();
        const main = wrapper.get<HTMLElement>("main#main-content").element;
        expect(main.classList.contains("overflow-y-auto")).toBe(false);
        expect(main.classList.contains("overflow-auto")).toBe(false);
    });
});
