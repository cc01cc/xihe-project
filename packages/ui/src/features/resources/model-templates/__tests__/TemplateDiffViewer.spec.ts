import { describe, expect, it } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { i18n } from "../../../../i18n";
import TemplateDiffViewer from "../TemplateDiffViewer.vue";

const original = ["{", '  "a": 1,', '  "b": 2,', '  "c": 3', "}"].join("\n");
const modified = ["{", '  "a": 9,', '  "b": 2,', '  "c": 4', "}"].join("\n");

function mountViewer() {
    return mount(TemplateDiffViewer, {
        props: { original, modified, language: "json" },
        global: {
            plugins: [i18n],
            stubs: {
                DiffView: {
                    props: ["diffViewMode", "diffViewWrap"],
                    template:
                        '<div data-testid="diff-stub" :data-mode="diffViewMode" :data-wrap="String(diffViewWrap)" />',
                },
            },
        },
    });
}

describe("TemplateDiffViewer", () => {
    it("reports the parsed addition and deletion line counts", async () => {
        const wrapper = mountViewer();
        await flushPromises();

        expect(wrapper.get('[data-testid="model-template-diff-added"]').text()).toBe("+2");
        expect(wrapper.get('[data-testid="model-template-diff-deleted"]').text()).toBe("-2");
    });

    it("starts unified and wrapped, with an explicit split toggle", async () => {
        const wrapper = mountViewer();
        await flushPromises();

        expect(
            wrapper.get('[data-testid="model-template-diff-unified"]').attributes("aria-pressed"),
        ).toBe("true");
        expect(wrapper.get('[data-testid="diff-stub"]').attributes("data-mode")).toBe("4");
        expect(wrapper.get('[data-testid="diff-stub"]').attributes("data-wrap")).toBe("true");

        await wrapper.get('[data-testid="model-template-diff-split"]').trigger("click");
        expect(wrapper.get('[data-testid="diff-stub"]').attributes("data-mode")).toBe("3");
        expect(wrapper.get('[data-testid="diff-stub"]').attributes("data-wrap")).toBe("true");
    });
});
