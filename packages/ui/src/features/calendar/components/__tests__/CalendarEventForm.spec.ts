import { mount } from "@vue/test-utils";
import { describe, expect, it } from "vitest";
import { i18n } from "../../../../i18n";
import CalendarEventForm from "../CalendarEventForm.vue";
import type { CalendarEventInput } from "../calendarTypes";

function mountActualForm() {
    i18n.global.locale.value = "zh-Hans";
    return mount(CalendarEventForm, {
        props: {
            view: "actual",
            submitting: false,
            errorText: "",
            workspaceScoped: true,
        },
        global: { plugins: [i18n] },
    });
}

describe("CalendarEventForm", () => {
    it("gives every form control a programmatic accessible name", () => {
        const wrapper = mountActualForm();
        const controls = wrapper.findAll("input, textarea, select");
        expect(controls.length).toBeGreaterThan(0);
        for (const control of controls) {
            expect(control.attributes("aria-label")).toBeTruthy();
        }
    });

    it("saves a user-authored actual immediately without a second confirmation", async () => {
        const wrapper = mountActualForm();
        await wrapper.get('[data-testid="calendar-form-title"]').setValue("系统巡检");

        await wrapper.get('[data-testid="calendar-event-form"]').trigger("submit");

        const emitted = wrapper.emitted("submit")?.[0]?.[0] as CalendarEventInput;
        expect(emitted.view).toBe("actual");
        expect(emitted.linkedRunId).toBeNull();
        expect(emitted.conclusion).toBeNull();
        expect(emitted.preparationEnabled).toBe(false);
        expect(wrapper.text()).not.toContain("只显示本人确认");
        expect(wrapper.text()).not.toContain("只记录本人确认");
    });
});
