import { mount } from "@vue/test-utils";
import { afterEach, describe, expect, it } from "vitest";

import { i18n } from "../../i18n";
import EntityPeekTrigger from "../EntityPeekTrigger.vue";
import type { EntityRef } from "../../lib/entityRoutes";
import type { EntityPeekProjection } from "../../lib/entityPeek";

const WORKSPACE = "11111111-1111-4111-8111-111111111111";
const TASK = "22222222-2222-4222-8222-222222222222";

function projection(overrides: Partial<EntityPeekProjection> = {}): EntityPeekProjection {
    return {
        kind: "task",
        id: TASK,
        workspaceId: WORKSPACE,
        title: "Ship the release gate",
        subtitle: "task-7",
        statusLabel: "In progress",
        summary: "Finish the acceptance checklist.",
        ...overrides,
    };
}

function mountTrigger(refValue: EntityRef, value: EntityPeekProjection | null = projection()) {
    return mount(EntityPeekTrigger, {
        props: { refValue, projection: value, label: "Preview task" },
        global: { plugins: [i18n] },
    });
}

afterEach(() => {
    document.body.innerHTML = "";
});

describe("EntityPeekTrigger", () => {
    it("keeps the trigger as a real link and opens the preview card", async () => {
        const wrapper = mountTrigger({ kind: "task", id: TASK, workspaceId: WORKSPACE });
        const trigger = wrapper.get("[data-entity-peek-trigger]");
        expect(trigger.attributes("href")).toBe(`/workbench/${WORKSPACE}/tasks?focus=task:${TASK}`);
        expect(wrapper.text()).toContain("Preview task");
        await trigger.trigger("focus");
        await new Promise((resolve) => setTimeout(resolve, 800));
        expect(wrapper.find('[data-slot="hover-card-content"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("supports a slot label while keeping the preview projection", () => {
        const wrapper = mount(EntityPeekTrigger, {
            props: {
                refValue: { kind: "decision", id: "decision-1", workspaceId: WORKSPACE },
                projection: projection({ kind: "decision", id: "decision-1", title: "Ruling" }),
            },
            slots: { default: "Ruling link" },
            global: { plugins: [i18n] },
        });
        expect(wrapper.get("[data-entity-peek-trigger]").text()).toContain("Ruling link");
        expect(wrapper.get("[data-entity-peek-trigger]").text()).toContain("Ruling link");
        wrapper.unmount();
    });

    it("does not render a link for an unaddressable target", () => {
        const wrapper = mountTrigger({ kind: "task", id: "" }, null);
        expect(wrapper.find("[data-entity-peek-trigger]").exists()).toBe(true);
        expect(wrapper.find("a").exists()).toBe(false);
        wrapper.unmount();
    });
});
