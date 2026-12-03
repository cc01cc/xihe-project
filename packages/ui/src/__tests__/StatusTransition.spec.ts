import { mount } from "@vue/test-utils";
import { describe, expect, it } from "vitest";
import StatusTransition from "../components/StatusTransition.vue";

describe("StatusTransition", () => {
    it("swaps the visible label when the state key changes", async () => {
        const wrapper = mount(StatusTransition, {
            props: { state: "running", label: "进行中" },
        });
        expect(wrapper.text()).toBe("进行中");
        await wrapper.setProps({ state: "completed", label: "已完成" });
        expect(wrapper.text()).toBe("已完成");
    });

    it("uses one transition identity per state, not a shared static node", async () => {
        const wrapper = mount(StatusTransition, {
            props: { state: "pending", label: "排队中" },
        });
        const before = wrapper.get("[data-status-state]").attributes("data-status-state");
        await wrapper.setProps({ state: "failed", label: "失败" });
        expect(wrapper.get("[data-status-state]").attributes("data-status-state")).toBe("failed");
        expect(before).toBe("pending");
    });

    it("can opt out of live announcements for decorative status repeats", () => {
        const wrapper = mount(StatusTransition, {
            props: { state: "completed", label: "已完成", live: false },
        });
        expect(wrapper.get("[data-status-state]").attributes("aria-live")).toBeUndefined();
    });
});
