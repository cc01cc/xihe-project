import { mount } from "@vue/test-utils";
import { describe, expect, it } from "vitest";
import { i18n } from "../../../../i18n";
import AttachmentPreviewStrip from "../components/input-area/AttachmentPreviewStrip.vue";

describe("AttachmentPreviewStrip", () => {
    it("keeps long attachment names fully visible and wraps them", () => {
        const fileName = "release-candidate-with-a-long-name-and-build-details.txt";
        const wrapper = mount(AttachmentPreviewStrip, {
            props: {
                attachments: [new File(["content"], fileName, { type: "text/plain" })],
                attachmentErrors: {},
                objectUrl: () => "",
            },
            global: { plugins: [i18n] },
        });
        const name = wrapper.get('[data-testid="attachment-name"]');

        expect(name.text()).toBe(fileName);
        expect(name.classes()).toContain("break-words");
        expect(name.classes()).toContain("whitespace-normal");
        expect(name.classes()).not.toContain("truncate");
        wrapper.unmount();
    });
});
