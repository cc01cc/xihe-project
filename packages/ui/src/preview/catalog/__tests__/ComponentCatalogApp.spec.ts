import { flushPromises, mount } from "@vue/test-utils";
import { describe, expect, it } from "vitest";
import ComponentCatalogApp from "../ComponentCatalogApp.vue";

describe("ComponentCatalogApp", () => {
    it("renders the generated inventory and filters by search", async () => {
        const wrapper = mount(ComponentCatalogApp, { attachTo: document.body });
        await flushPromises();

        expect(wrapper.text()).toContain("XH UI 组件目录");
        expect(wrapper.findAll('[data-testid^="catalog-row-"]').length).toBeGreaterThan(100);

        await wrapper.get('[data-testid="catalog-search"]').setValue("Button");
        await flushPromises();

        expect(wrapper.find('[data-testid="catalog-row-Button"]').exists()).toBe(true);
        expect(wrapper.findAll('[data-testid^="catalog-row-"]').length).toBeLessThan(20);
        expect(wrapper.find('[data-testid="catalog-row-Accordion"]').exists()).toBe(false);

        await wrapper.get('[data-testid="catalog-clear"]').trigger("click");
        await flushPromises();
        expect(wrapper.findAll('[data-testid^="catalog-row-"]').length).toBeGreaterThan(100);

        wrapper.unmount();
    });
});
