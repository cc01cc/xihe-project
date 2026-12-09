/**
 * WUI-009：设置域页是懒加载块，块解码前内容列不能是空白。
 *
 * <p>判据是**行为**而不是模板字符串：路由页块挂起时，`Suspense` 回退面必须在屏、
 * 带可见文案与骨架；块解析完成后回退面消失、真实页面出现。</p>
 */
import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createMemoryHistory, createRouter } from "vue-router";
import { createPinia, setActivePinia } from "pinia";
import { defineAsyncComponent, defineComponent, nextTick } from "vue";
import { i18n } from "../../i18n";
import SettingsLayout from "../SettingsLayout.vue";

function mountRouterWith(component: ReturnType<typeof defineComponent>) {
    const router = createRouter({
        history: createMemoryHistory(),
        routes: [{ path: "/settings/instance/model-config", component }],
    });
    return { router };
}

async function mountAtPending() {
    let resolveLoader!: () => void;
    const pending = new Promise<void>((resolve) => {
        resolveLoader = resolve;
    });
    const resolvedPage = defineComponent({
        name: "ResolvedSettingsPage",
        template: '<div data-testid="resolved-settings-page">ready</div>',
    });
    const lazyPage = defineAsyncComponent(() =>
        pending.then(() => ({ __esModule: true, default: resolvedPage })),
    );
    const { router } = mountRouterWith(lazyPage);
    await router.push("/settings/instance/model-config");
    await router.isReady();
    const wrapper = mount(SettingsLayout, {
        global: {
            plugins: [router, i18n, createPinia()],
            stubs: {
                SettingsSidebar: { template: '<div data-testid="settings-sidebar-stub" />' },
                SettingsLayerHeader: {
                    template: '<div data-testid="settings-layer-header-stub"><slot /></div>',
                },
                BackToChatButton: { template: "<button />" },
            },
        },
    });
    await nextTick();
    return { wrapper, resolveLoader };
}

beforeEach(() => {
    setActivePinia(createPinia());
    vi.stubGlobal(
        "fetch",
        vi.fn<typeof fetch>(() => new Promise<Response>(() => undefined)),
    );
});

describe("SettingsLayout · 懒加载块首帧（WUI-009）", () => {
    it("块挂起时显示可见加载面，解析完成后换成真实页面", async () => {
        const { wrapper, resolveLoader } = await mountAtPending();

        const fallback = wrapper.find('[data-testid="settings-route-chunk-loading"]');
        expect(fallback.exists()).toBe(true);
        expect(fallback.attributes("aria-busy")).toBe("true");
        expect(fallback.text().trim().length).toBeGreaterThan(0);
        expect(fallback.findAll('[data-slot="skeleton"]').length).toBeGreaterThan(1);
        expect(wrapper.find('[data-testid="resolved-settings-page"]').exists()).toBe(false);

        resolveLoader();
        await flushPromises();

        expect(wrapper.find('[data-testid="resolved-settings-page"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="settings-route-chunk-loading"]').exists()).toBe(false);
        wrapper.unmount();
    });
});
