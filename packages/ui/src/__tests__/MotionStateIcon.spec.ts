import { mount } from "@vue/test-utils";
import { describe, expect, it } from "vitest";
import MotionStateIcon from "../components/MotionStateIcon.vue";

describe("MotionStateIcon", () => {
    it("maps thinking to a breathing icon and running to a spin", () => {
        const thinking = mount(MotionStateIcon, { props: { state: "thinking" } });
        expect(thinking.attributes("data-motion-state")).toBe("thinking");
        expect(thinking.classes()).toContain("motion-state-thinking");
        const running = mount(MotionStateIcon, { props: { state: "running" } });
        expect(running.classes()).toContain("animate-spin");
        expect(running.classes()).toContain("motion-reduce:animate-none");
    });

    it("keeps terminal states static and lets callers override the icon", () => {
        const completed = mount(MotionStateIcon, { props: { state: "completed" } });
        expect(completed.classes()).toContain("motion-state-completed");
        expect(completed.classes()).not.toContain("animate-spin");
        const failed = mount(MotionStateIcon, { props: { state: "failed" } });
        expect(failed.attributes("data-motion-state")).toBe("failed");
    });
});
