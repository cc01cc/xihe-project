import { mount } from "@vue/test-utils";
import { describe, expect, it } from "vitest";
import { i18n } from "../i18n";
import LoadingSurface from "../components/LoadingSurface.vue";

describe("LoadingSurface", () => {
    it("announces loading once and keeps the skeleton silent", () => {
        const wrapper = mount(LoadingSurface, {
            props: { rows: 2 },
            global: { plugins: [i18n] },
        });
        const box = wrapper.get('[data-testid="loading-surface"]');
        expect(box.attributes("role")).toBe("status");
        expect(box.attributes("aria-live")).toBe("polite");
        expect(box.text()).toContain(i18n.global.t("common.loading"));
        const skeleton = box.get('div[aria-hidden="true"]');
        expect(skeleton.text()).toBe("");
        expect(skeleton.findAll("div")).toHaveLength(2);
        expect(skeleton.findAll('[data-slot="skeleton"]')).toHaveLength(2);
    });

    it("uses the running motion primitive rather than a bespoke spinner", () => {
        const wrapper = mount(LoadingSurface, { global: { plugins: [i18n] } });
        expect(wrapper.get('[data-motion-state="running"]').classes()).toContain("animate-spin");
    });

    it("gives every surface its own label and testid", () => {
        const first = mount(LoadingSurface, {
            props: { label: "正在读取技能", testid: "surface-a" },
            global: { plugins: [i18n] },
        });
        const second = mount(LoadingSurface, {
            props: { label: "正在读取知识库", testid: "surface-b" },
            global: { plugins: [i18n] },
        });
        expect(first.get('[data-testid="surface-a"]').text()).toContain("正在读取技能");
        expect(second.get('[data-testid="surface-b"]').text()).toContain("正在读取知识库");
    });
});
