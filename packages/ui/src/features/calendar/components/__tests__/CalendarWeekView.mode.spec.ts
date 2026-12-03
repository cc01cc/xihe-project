import { beforeEach, describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { i18n } from "../../../../i18n";
import CalendarWeekView from "../CalendarWeekView.vue";

function mountWeek(mode?: "schedule" | "actual") {
    return mount(CalendarWeekView, {
        props: {
            events: [],
            busyBlocks: [],
            anchor: new Date("2026-12-02T12:00:00Z"),
            ...(mode ? { mode } : {}),
        },
        global: { plugins: [i18n] },
    });
}

describe("CalendarWeekView empty-state mode", () => {
    beforeEach(() => {
        i18n.global.locale.value = "zh-Hans";
    });

    it("keeps schedule wording in the default schedule mode", () => {
        const view = mountWeek();
        const text = view.get('[data-testid="calendar-week-view"]').text();

        expect(text).toContain("这一周还没有安排");
        expect(text).toContain("新建日程");
        expect(text).not.toContain("实际记录");
        expect(view.get('[data-testid="calendar-week-grid"]').attributes("aria-label")).toBe(
            "周时间网格",
        );
    });

    it("uses actual-record wording without promising a new schedule", () => {
        const view = mountWeek("actual");
        const text = view.get('[data-testid="calendar-week-view"]').text();

        expect(text).toContain("这一周还没有实际记录");
        expect(text).toContain("记录一条实际活动");
        expect(text).not.toContain("新建日程");
        expect(view.get('[data-testid="calendar-week-grid"]').attributes("aria-label")).toBe(
            "实际周时间网格",
        );
    });
});
