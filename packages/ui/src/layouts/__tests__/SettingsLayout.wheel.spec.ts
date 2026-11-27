/**
 * task-1405 C5：滚轮只在右侧内容列生效 ⇒ 鼠标停在左侧导航/页头时整页滚不动。
 *
 * <p>判据是**行为**：把滚轮事件派发到内容列之外的区域，内容列的 `scrollTop` 必须跟着变；
 * 派发到内容列内部则不能重复处理（否则一次滚两倍）。jsdom 没有布局引擎，
 * 所以显式给 `scrollHeight/clientHeight` 赋可滚动读数 —— 这不是掩盖，是让判据可被执行。</p>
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
    it("滚轮在左侧导航上时转发给内容列", () => {
        const wrapper = mountLayout();
        const main = wrapper.get<HTMLElement>("main#main-content").element;
        makeScrollable(main);
        const sidebar = wrapper.get('[data-testid="settings-sidebar-scope"]').element;
        sidebar.dispatchEvent(new WheelEvent("wheel", { deltaY: 120, bubbles: true }));
        expect(main.scrollTop).toBe(120);
    });

    it("滚轮已在内容列内时不重复处理（避免一次滚两倍）", () => {
        const wrapper = mountLayout();
        const main = wrapper.get<HTMLElement>("main#main-content").element;
        makeScrollable(main);
        main.dispatchEvent(new WheelEvent("wheel", { deltaY: 120, bubbles: true }));
        expect(main.scrollTop).toBe(0);
    });

    it("内容列本来就不需要滚动时保持不动", () => {
        const wrapper = mountLayout();
        const main = wrapper.get<HTMLElement>("main#main-content").element;
        Object.defineProperty(main, "scrollHeight", { value: 100, configurable: true });
        Object.defineProperty(main, "clientHeight", { value: 100, configurable: true });
        const header = wrapper.get('[data-testid="settings-layer-header-stub"]').element;
        header.dispatchEvent(new WheelEvent("wheel", { deltaY: 120, bubbles: true }));
        expect(main.scrollTop).toBe(0);
    });
});
