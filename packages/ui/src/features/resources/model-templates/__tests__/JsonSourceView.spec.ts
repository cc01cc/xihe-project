import { afterEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { i18n } from "../../../../i18n";
import JsonSourceView from "../JsonSourceView.vue";

const toastMocks = vi.hoisted(() => ({
    success: vi.fn<(message?: string) => void>(),
    error: vi.fn<(message?: string) => void>(),
}));

vi.mock("vue-sonner", () => ({
    toast: toastMocks,
}));

describe("JsonSourceView", () => {
    const clipboardDescriptor = Object.getOwnPropertyDescriptor(navigator, "clipboard");
    const modelToken = String.fromCharCode(36) + "{xh.model}";

    afterEach(() => {
        if (clipboardDescriptor) {
            Object.defineProperty(navigator, "clipboard", clipboardDescriptor);
        } else {
            Reflect.deleteProperty(navigator, "clipboard");
        }
        vi.clearAllMocks();
    });

    it("copies the formatted source from the visible editor", async () => {
        const writeText = vi.fn<(text: string) => Promise<void>>().mockResolvedValue(undefined);
        Object.defineProperty(navigator, "clipboard", {
            configurable: true,
            value: { writeText },
        });
        const wrapper = mount(JsonSourceView, {
            props: {
                value: JSON.stringify({ model: modelToken }),
                testId: "request-json",
            },
            global: { plugins: [i18n] },
        });
        await flushPromises();

        expect(wrapper.find('[data-testid="request-json"]').exists()).toBe(true);
        expect(wrapper.find(".cm-gutters").exists()).toBe(true);
        await wrapper.get('[data-testid="request-json-copy"]').trigger("click");
        await flushPromises();

        expect(writeText).toHaveBeenCalledWith(JSON.stringify({ model: modelToken }, null, 2));
        expect(toastMocks.success).toHaveBeenCalledWith(
            i18n.global.t("resources.modelTemplates.copyJsonSuccess"),
        );
        wrapper.unmount();
    });
});
