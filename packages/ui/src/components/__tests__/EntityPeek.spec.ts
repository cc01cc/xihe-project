import { mount } from "@vue/test-utils";
import { describe, expect, it } from "vitest";

import { i18n } from "../../i18n";
import EntityPeek from "../EntityPeek.vue";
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
        status: "in_progress",
        statusLabel: "进行中",
        summary: "Finish the acceptance checklist before the cut.",
        timeLabel: "2026/12/3 10:00",
        participants: ["Lead", "Reviewer"],
        refs: [{ kind: "decision", id: "decision-1", workspaceId: WORKSPACE }],
        ...overrides,
    };
}

function mountPeek(refValue: EntityRef, value: EntityPeekProjection | null = null) {
    return mount(EntityPeek, {
        props: { refValue, projection: value },
        global: { plugins: [i18n] },
    });
}

describe("EntityPeek", () => {
    it("renders the task projection with a real link and linked refs", () => {
        const wrapper = mountPeek({ kind: "task", id: TASK, workspaceId: WORKSPACE }, projection());
        expect(wrapper.get('[data-testid="entity-peek"]').attributes("data-entity-kind")).toBe(
            "task",
        );
        expect(wrapper.text()).toContain("Ship the release gate");
        expect(wrapper.text()).toContain("进行中");
        expect(wrapper.text()).toContain("Lead · Reviewer");
        expect(wrapper.text()).toContain("决策");
        expect(wrapper.get("a").attributes("href")).toBe(
            `/workbench/${WORKSPACE}/tasks?focus=task:${TASK}`,
        );
        wrapper.unmount();
    });

    it("uses the stable kind:id fallback when the projection is absent", () => {
        const wrapper = mountPeek({ kind: "decision", id: "decision-1", workspaceId: WORKSPACE });
        expect(wrapper.text()).toContain("decision:decision-1");
        expect(wrapper.text()).toContain("决策");
        expect(wrapper.get("a").attributes("href")).toBe(
            `/workbench/${WORKSPACE}/decisions?focus=decision:decision-1`,
        );
        wrapper.unmount();
    });

    it("does not render a dead link for an unaddressable entity", () => {
        const wrapper = mountPeek({ kind: "task", id: "" });
        expect(wrapper.find("a").exists()).toBe(false);
        expect(wrapper.text()).toContain("打开");
        wrapper.unmount();
    });

    it("falls back when a projection names a different entity", () => {
        const wrapper = mountPeek(
            { kind: "task", id: TASK, workspaceId: WORKSPACE },
            projection({ kind: "decision" }),
        );
        expect(wrapper.text()).toContain(`task:${TASK}`);
        wrapper.unmount();
    });

    it("keeps keyboard focus visible on the open link", () => {
        const wrapper = mountPeek({ kind: "session", id: "session-1", workspaceId: WORKSPACE });
        expect(wrapper.findAll("a").at(-1)!.classes()).toContain("focus-visible:ring-2");
        wrapper.unmount();
    });
});
