import { flushPromises, mount } from "@vue/test-utils";
import { describe, expect, it } from "vitest";
import { createMemoryHistory, createRouter } from "vue-router";
import { i18n } from "../../../i18n";
import ComponentsCatalogView from "../ComponentsCatalogView.vue";
import { COMPONENT_CATALOG } from "../../../preview/catalog/component-catalog.generated";

async function mountView(path = "/components") {
    const router = createRouter({
        history: createMemoryHistory(),
        routes: [
            { path: "/components", component: ComponentsCatalogView },
            { path: "/workbench", component: { template: "<div />" } },
        ],
    });
    await router.push(path);
    await router.isReady();
    const wrapper = mount(ComponentsCatalogView, { global: { plugins: [router, i18n] } });
    await wrapper.vm.$nextTick();
    return { wrapper, router };
}

describe("ComponentsCatalogView", () => {
    it("renders the existing read-only catalog at /components", async () => {
        i18n.global.locale.value = "zh-Hans";
        const { wrapper } = await mountView();
        expect(wrapper.find('[data-testid="components-catalog-page"]').exists()).toBe(true);
        expect(wrapper.findAll('[data-testid^="catalog-row-"]')).toHaveLength(
            COMPONENT_CATALOG.summary.components,
        );
        expect(wrapper.find('[data-testid="catalog-search"]').exists()).toBe(true);
        expect(wrapper.text()).toContain("UI 组件目录");
        wrapper.unmount();
    });

    it("resolves category descriptions from the locale, not the generated Chinese snapshot", async () => {
        i18n.global.locale.value = "en";
        const { wrapper } = await mountView();
        expect(wrapper.text()).toContain("Buttons and command entry points");
        expect(wrapper.text()).not.toContain("动作与命令入口");
        wrapper.unmount();
    });

    it("uses the stable named route and its back action returns to the workbench", async () => {
        i18n.global.locale.value = "zh-Hans";
        const { wrapper, router } = await mountView();
        await wrapper.get('[data-testid="components-catalog-back"]').trigger("click");
        await flushPromises();
        expect(router.currentRoute.value.path).toBe("/workbench");
        wrapper.unmount();
    });
});
