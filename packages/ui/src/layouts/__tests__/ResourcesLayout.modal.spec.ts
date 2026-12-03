import { describe, expect, it, vi } from "vitest";
import { defineComponent, nextTick } from "vue";
import { mount } from "@vue/test-utils";
import { createPinia } from "pinia";
import ResourcesLayout from "../ResourcesLayout.vue";
import { expectModalDialog } from "../../test-utils/modalDialog";
import { i18n } from "../../i18n";

const routeState = vi.hoisted(() => ({
    path: "/resources/credentials",
    fullPath: "/resources/credentials",
    meta: { resourceId: "credentials" } as Record<string, unknown>,
    query: {} as Record<string, string>,
}));

vi.mock("vue-router", () => ({
    useRoute: () => routeState,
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

const ResourcesNavStub = defineComponent({
    name: "SettingsResourceNav",
    inheritAttrs: false,
    props: {
        groupLabelKey: String,
        items: Array,
        activeId: String,
    },
    template: `
        <nav>
            <button type="button" data-testid="resources-nav-first">凭据</button>
            <button type="button" data-testid="resources-nav-last">知识库</button>
        </nav>
    `,
});

function mountLayout() {
    return mount(ResourcesLayout, {
        global: {
            plugins: [i18n, createPinia()],
            stubs: {
                Breadcrumb: { template: "<nav><slot /></nav>" },
                BreadcrumbItem: { template: "<span><slot /></span>" },
                BreadcrumbLink: { template: "<span><slot /></span>" },
                BreadcrumbList: { template: "<ol><slot /></ol>" },
                BreadcrumbPage: { template: "<span><slot /></span>" },
                BreadcrumbSeparator: { template: "<span>/</span>" },
                ResourceLayerTabs: { template: "<div />" },
                RouterView: { template: "<main data-testid='router-view-stub' />" },
                "router-link": { template: "<a><slot /></a>" },
                SettingsResourceNav: ResourcesNavStub,
            },
        },
        attachTo: document.body,
    });
}

async function settleModal() {
    await nextTick();
    await new Promise((resolve) => requestAnimationFrame(() => resolve(null)));
    await nextTick();
}

async function openDrawer() {
    const wrapper = mountLayout();
    const toggle = wrapper.get('[data-testid="resources-drawer-toggle"]');
    (toggle.element as HTMLElement).focus();
    await toggle.trigger("click");
    await settleModal();
    return { wrapper, toggle };
}

describe("ResourcesLayout 资源区移动抽屉（task-1845）", () => {
    it("使用真模态 Sheet，打开后焦点进入且背景从可访问树隐藏", async () => {
        const { wrapper } = await openDrawer();
        const drawer = document.body.querySelector(
            '[data-testid="resources-drawer"]',
        ) as HTMLElement | null;

        expect(drawer).toBeTruthy();
        expectModalDialog("resources-drawer", "dialog", "资源导航面板");
        expect(drawer!.contains(document.activeElement)).toBe(true);

        const header = wrapper.get('[data-testid="resources-header"]').element;
        expect(header.closest('[aria-hidden="true"]')).toBeTruthy();

        wrapper.unmount();
    });

    it("Escape 关闭抽屉并把焦点还给触发按钮", async () => {
        const { wrapper, toggle } = await openDrawer();

        document.dispatchEvent(
            new KeyboardEvent("keydown", { key: "Escape", code: "Escape", bubbles: true }),
        );
        await settleModal();

        expect(document.body.querySelector('[data-testid="resources-drawer"]')).toBeNull();
        expect(document.activeElement).toBe(toggle.element);

        wrapper.unmount();
    });

    it("Tab 与 Shift+Tab 在抽屉内部循环，不进入背景", async () => {
        const { wrapper } = await openDrawer();
        const drawer = document.body.querySelector(
            '[data-testid="resources-drawer"]',
        ) as HTMLElement;
        const triggers = Array.from(
            drawer.querySelectorAll<HTMLElement>("button, [href], input, select, textarea"),
        );

        expect(triggers.length).toBeGreaterThanOrEqual(3);
        const first = triggers[0];
        const last = triggers.at(-1)!;

        last.focus();
        last.dispatchEvent(
            new KeyboardEvent("keydown", { key: "Tab", code: "Tab", bubbles: true }),
        );
        await nextTick();
        expect(document.activeElement).toBe(first);

        first.focus();
        first.dispatchEvent(
            new KeyboardEvent("keydown", {
                key: "Tab",
                code: "Tab",
                shiftKey: true,
                bubbles: true,
            }),
        );
        await nextTick();
        expect(document.activeElement).toBe(last);

        wrapper.unmount();
    });
});
