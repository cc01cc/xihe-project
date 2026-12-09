import { flushPromises, mount } from "@vue/test-utils";
import { describe, expect, it } from "vitest";
import ComponentCatalogApp from "../ComponentCatalogApp.vue";
import { COMPONENT_CATALOG } from "../component-catalog.generated";
import { i18n } from "../../../i18n";

async function mountCatalog() {
    const wrapper = mount(ComponentCatalogApp, {
        attachTo: document.body,
        global: { plugins: [i18n] },
    });
    await flushPromises();
    return wrapper;
}

describe("ComponentCatalogApp", () => {
    it("renders category counts and one entry per component", async () => {
        const wrapper = await mountCatalog();

        expect(wrapper.text()).toContain("UI 组件目录");
        expect(wrapper.findAll('[data-testid^="catalog-row-"]')).toHaveLength(
            COMPONENT_CATALOG.summary.components,
        );
        expect(wrapper.findAll('[data-testid^="catalog-preview-"]')).toHaveLength(
            COMPONENT_CATALOG.categories
                .flatMap((group) => group.components)
                .filter((component) => component.hasLivePreview).length,
        );
        expect(wrapper.findAll('[data-testid^="catalog-group-"]')).toHaveLength(
            COMPONENT_CATALOG.summary.categories,
        );

        for (const group of COMPONENT_CATALOG.categories) {
            const label = i18n.global.t(
                `catalog.categories.${group.id}`,
                {},
                { locale: "zh-Hans" },
            );
            expect(wrapper.get(`[data-testid="catalog-category-${group.id}"]`).text()).toContain(
                label,
            );
        }
        expect(wrapper.get('[data-testid="catalog-category-button"]').text()).toContain("按钮");
        expect(wrapper.get('[data-testid="catalog-status-canonical"]').text()).toContain(
            String(COMPONENT_CATALOG.summary.statuses.canonical),
        );

        wrapper.unmount();
    });

    it("filters by search and shows previews only for renderable entries", async () => {
        const wrapper = await mountCatalog();

        await wrapper.get('[data-testid="catalog-search"]').setValue("Button");
        await flushPromises();

        expect(wrapper.find('[data-testid="catalog-row-Button"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="catalog-row-Accordion"]').exists()).toBe(false);
        expect(wrapper.findAll('[data-testid^="catalog-row-"]').length).toBeLessThan(
            COMPONENT_CATALOG.summary.components,
        );
        expect(wrapper.find('[data-testid="catalog-preview-Button"]').exists()).toBe(true);

        await wrapper.get('[data-testid="catalog-search"]').setValue("AccordionItem");
        await flushPromises();
        expect(wrapper.find('[data-testid="catalog-preview-AccordionItem"]').exists()).toBe(false);

        await wrapper.get('[data-testid="catalog-clear"]').trigger("click");
        await flushPromises();
        expect(wrapper.findAll('[data-testid^="catalog-row-"]')).toHaveLength(
            COMPONENT_CATALOG.summary.components,
        );

        wrapper.unmount();
    });

    it("filters by status and shows the empty state with an exit action", async () => {
        const wrapper = await mountCatalog();

        await wrapper.get('[data-testid="catalog-status-not-indexed"]').trigger("click");
        await flushPromises();
        expect(wrapper.findAll('[data-testid^="catalog-row-"]')).toHaveLength(
            COMPONENT_CATALOG.summary.statuses["not-indexed"],
        );
        expect(wrapper.find('[data-testid="catalog-status-badge-SheetOverlay"]').text()).toBe(
            "未接入",
        );

        await wrapper.get('[data-testid="catalog-category-button"]').trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="catalog-empty-clear"]').exists()).toBe(true);
        expect(wrapper.text()).toContain("没有匹配组件");

        await wrapper.get('[data-testid="catalog-empty-clear"]').trigger("click");
        await flushPromises();
        expect(wrapper.findAll('[data-testid^="catalog-row-"]')).toHaveLength(
            COMPONENT_CATALOG.summary.components,
        );

        wrapper.unmount();
    });
});
