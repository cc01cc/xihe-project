import { describe, expect, it, vi } from "vitest";
import { mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import ToolOutputBlock from "../components/ToolOutputBlock.vue";

const i18n = createI18n({
    legacy: false,
    locale: "en",
    messages: {
        en: {
            chat: {
                copy: "Copy",
                copied: "Copied",
                jobOutputMore: "Load more",
                toolCard: { truncated: "Output truncated" },
            },
        },
    },
});

describe("ToolOutputBlock", () => {
    it("loads more locally and copies the complete available payload", async () => {
        const text = `${"a".repeat(2500)}TAIL`;
        const writeText = vi.fn<(value: string) => Promise<void>>().mockResolvedValue(undefined);
        Object.defineProperty(navigator, "clipboard", {
            configurable: true,
            value: { writeText },
        });
        const wrapper = mount(ToolOutputBlock, {
            props: { text, testid: "output" },
            global: { plugins: [i18n] },
        });

        expect(wrapper.get('[data-testid="output"]').text()).toBe("a".repeat(2000));
        expect(wrapper.text()).toContain("Output truncated");

        await wrapper.get('[data-testid="output-more"]').trigger("click");
        expect(wrapper.get('[data-testid="output"]').text()).toContain("TAIL");

        await wrapper.get('[data-testid="output-copy"]').trigger("click");
        expect(writeText).toHaveBeenCalledWith(text);
        expect(wrapper.get('[data-testid="output-copy"]').text()).toBe("Copied");
    });

    it("keeps the server truncation warning when no more bytes are available locally", () => {
        const wrapper = mount(ToolOutputBlock, {
            props: {
                text: "head",
                testid: "output",
                wireTruncated: true,
                wireBytes: 120000,
            },
            global: { plugins: [i18n] },
        });

        expect(wrapper.find('[data-testid="output-more"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="output-truncated"]').text()).toContain("120000");
    });
});
