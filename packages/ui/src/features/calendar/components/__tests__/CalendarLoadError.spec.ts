import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { i18n } from "../../../../i18n";
import CalendarLoadError from "../CalendarLoadError.vue";

function mountError(error: { copy: string; code?: string; technicalDetail?: string }) {
    return mount(CalendarLoadError, {
        props: {
            error: {
                copy: error.copy,
                code: error.code ?? null,
                technicalDetail: error.technicalDetail ?? null,
            },
        },
        global: { plugins: [i18n] },
    });
}

describe("CalendarLoadError", () => {
    it("keeps the existing calendar error contract and retry event", async () => {
        const view = mountError({
            copy: "calendar refused",
            code: "E_CAL",
            technicalDetail: "stack",
        });

        expect(view.get('[data-testid="calendar-error"]').attributes("role")).toBe("alert");
        await view.get('[data-testid="calendar-error-detail-toggle"]').trigger("click");
        expect(view.get('[data-testid="calendar-error-code"]').text()).toContain("E_CAL");
        expect(view.get('[data-testid="calendar-error-detail-body"]').text()).toBe("stack");
        const buttons = view.findAll("button");
        await buttons[buttons.length - 1]!.trigger("click");
        expect(view.emitted("retry")).toHaveLength(1);
    });

    it("renders without technical detail when the presentation has none", () => {
        const view = mountError({ copy: "plain failure" });

        expect(view.find('[data-testid="calendar-error-detail-toggle"]').exists()).toBe(false);
        expect(view.get('[data-testid="calendar-error"]').text()).toContain("plain failure");
    });
});
