import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { i18n } from "../../../../i18n";
import CalendarMiniMonth from "../CalendarMiniMonth.vue";

describe("CalendarMiniMonth accessibility", () => {
    it("keeps out-of-month dates on the readable muted token instead of 50% alpha", () => {
        const wrapper = mount(CalendarMiniMonth, {
            props: { anchor: new Date(2026, 11, 15) },
            global: { plugins: [i18n] },
        });

        const outside = wrapper.findAll('[data-out-of-month="true"]');
        expect(outside.length).toBeGreaterThan(0);
        for (const day of outside) {
            expect(day.classes()).toContain("calendar-mini-day-outside");
            expect(day.classes()).not.toContain("text-muted-foreground/50");
            expect(day.attributes("aria-label")).toBeTruthy();
        }

        const inside = wrapper.find('[data-out-of-month="false"]');
        expect(inside.exists()).toBe(true);
        expect(inside.classes()).toContain("text-foreground");
    });
});
