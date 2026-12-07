import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { i18n } from "../../../../i18n";
import CalendarPeriodControls from "../CalendarPeriodControls.vue";

function mountControls(prefix?: string) {
    return mount(CalendarPeriodControls, {
        props: { label: "December 2026", ...(prefix ? { prefix } : {}) },
        global: { plugins: [i18n] },
    });
}

describe("CalendarPeriodControls", () => {
    it("keeps the schedule test ids and emits previous/next/today", async () => {
        const view = mountControls();

        expect(view.get('[data-testid="calendar-period-label"]').text()).toBe("December 2026");
        await view.get('[data-testid="calendar-period-prev"]').trigger("click");
        await view.get('[data-testid="calendar-period-next"]').trigger("click");
        await view.get('[data-testid="calendar-period-today"]').trigger("click");

        expect(view.emitted("previous")).toHaveLength(1);
        expect(view.emitted("next")).toHaveLength(1);
        expect(view.emitted("today")).toHaveLength(1);
    });

    it("uses the actual-view prefix without changing labels", () => {
        const view = mountControls("calendar-actual");

        expect(view.find('[data-testid="calendar-actual-period-prev"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-actual-period-today"]').exists()).toBe(true);
        expect(view.find('[data-testid="calendar-period-prev"]').exists()).toBe(false);
        expect(view.get('[data-testid="calendar-actual-period-label"]').text()).toBe(
            "December 2026",
        );
    });
});
