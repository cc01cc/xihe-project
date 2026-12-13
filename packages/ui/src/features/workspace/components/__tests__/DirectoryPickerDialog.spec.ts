import { flushPromises, mount } from "@vue/test-utils";
import { describe, expect, it, vi } from "vitest";
import { i18n } from "../../../../i18n";
import { api, ApiError } from "../../../../composables/api";
import DirectoryPickerDialog from "../DirectoryPickerDialog.vue";

describe("directory picker errors", () => {
    it("shows a readable error and code for an unreadable path", async () => {
        vi.spyOn(api, "listImportSourceRoots").mockResolvedValue([]);
        vi.spyOn(api, "listImportSources").mockRejectedValue(
            new ApiError({
                status: 400,
                code: "INVALID_REQUEST",
                detail: "source path is not readable",
                requestId: "test-request",
            }),
        );
        const wrapper = mount(DirectoryPickerDialog, {
            props: { open: true, initialPath: "C:/missing" },
            global: { plugins: [i18n], stubs: { teleport: true } },
        });
        await flushPromises();
        expect(wrapper.text()).toContain("目录不可读取");
        expect(wrapper.text()).toContain("INVALID_REQUEST");
        expect(wrapper.text()).not.toContain("API error 502");
        wrapper.unmount();
        vi.restoreAllMocks();
    });
});
