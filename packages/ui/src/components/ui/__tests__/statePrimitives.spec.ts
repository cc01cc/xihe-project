import { mount } from "@vue/test-utils";
import { describe, expect, it } from "vitest";
import { createI18n } from "vue-i18n";
import { AlertCircle } from "@lucide/vue";
import { Alert } from "../alert";
import { Badge, StatusBadge } from "../badge";
import { FieldLabel } from "../field";
import { Skeleton } from "../skeleton";

const i18n = createI18n({
    legacy: false,
    locale: "zh-Hans",
    messages: { "zh-Hans": { common: { required: "必填" } } },
});

describe("state primitives", () => {
    it("Alert lets non-blocking feedback opt out of role=alert", () => {
        const wrapper = mount(Alert, {
            props: { role: "status", variant: "warning" },
            slots: { default: "Heads up" },
        });
        expect(wrapper.attributes("role")).toBe("status");
        expect(wrapper.attributes("data-slot")).toBe("alert");
        expect(wrapper.attributes("data-variant")).toBe("warning");

        const blocking = mount(Alert, { slots: { default: "Failed" } });
        expect(blocking.attributes("role")).toBe("alert");
    });

    it("Badge renders inline by default and exposes the semantic variant", () => {
        const wrapper = mount(Badge, {
            props: { variant: "success" },
            slots: { default: "Ready" },
        });
        expect(wrapper.element.tagName).toBe("SPAN");
        expect(wrapper.attributes("data-variant")).toBe("success");
    });

    it("StatusBadge maps a semantic tone to Badge and hides its icon from AT", () => {
        const wrapper = mount(StatusBadge, {
            props: { tone: "warning", label: "Degraded", icon: AlertCircle },
        });
        expect(wrapper.attributes("data-status-tone")).toBe("warning");
        expect(wrapper.attributes("data-variant")).toBe("warning");
        expect(wrapper.text()).toContain("Degraded");
        expect(wrapper.get("svg").attributes("aria-hidden")).toBe("true");
    });

    it("Skeleton is decorative by default", () => {
        const wrapper = mount(Skeleton);
        expect(wrapper.attributes("data-slot")).toBe("skeleton");
        expect(wrapper.attributes("aria-hidden")).toBe("true");
    });

    it("FieldLabel renders one visual and one screen-reader required marker", () => {
        const wrapper = mount(FieldLabel, {
            props: { required: true },
            slots: { default: "Name" },
            global: { plugins: [i18n] },
        });
        expect(wrapper.text()).toContain("Name");
        expect(wrapper.get(".text-destructive").text()).toBe("*");
        expect(wrapper.get(".sr-only").text()).toBe("必填");
    });
});
