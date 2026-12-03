import { mount } from "@vue/test-utils";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import NewEntityFlash from "../components/NewEntityFlash.vue";

describe("NewEntityFlash", () => {
    beforeEach(() => {
        vi.useFakeTimers();
    });
    afterEach(() => {
        vi.useRealTimers();
    });

    it("does not flash restored rows by default", () => {
        const wrapper = mount(NewEntityFlash, { props: { entityKey: "row-1" } });
        expect(
            wrapper.get('[data-testid="new-entity-flash"]').attributes("data-new-entity-flash"),
        ).toBe("false");
    });

    it("flashes on mount only when explicitly requested, then settles", async () => {
        const wrapper = mount(NewEntityFlash, {
            props: { entityKey: "row-1", flashOnMount: true, durationMs: 100 },
        });
        await wrapper.vm.$nextTick();
        expect(wrapper.attributes("data-new-entity-flash")).toBe("true");
        vi.advanceTimersByTime(100);
        await wrapper.vm.$nextTick();
        expect(wrapper.attributes("data-new-entity-flash")).toBe("false");
    });

    it("flashes when a different entity replaces the current one", async () => {
        const wrapper = mount(NewEntityFlash, { props: { entityKey: "row-1", durationMs: 100 } });
        await wrapper.setProps({ entityKey: "row-2" });
        expect(wrapper.attributes("data-new-entity-flash")).toBe("true");
        vi.advanceTimersByTime(100);
        await wrapper.vm.$nextTick();
        expect(wrapper.attributes("data-new-entity-flash")).toBe("false");
    });
});
