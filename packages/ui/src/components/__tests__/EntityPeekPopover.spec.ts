import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { afterEach, describe, expect, it, vi } from "vitest";
import { h, nextTick } from "vue";

import { i18n } from "../../i18n";
import EntityPeekPopover from "../EntityPeekPopover.vue";
import type { EntityRef } from "../../lib/entityRoutes";
import type { EntityPeekProjection } from "../../lib/entityPeek";

const WORKSPACE = "11111111-1111-4111-8111-111111111111";
const TASK = "22222222-2222-4222-8222-222222222222";
const DECISION = "33333333-3333-4333-8333-333333333333";

const refValue: EntityRef = { kind: "task", id: TASK, workspaceId: WORKSPACE };
const projection: EntityPeekProjection = {
    kind: "task",
    id: TASK,
    workspaceId: WORKSPACE,
    title: "Ship the release gate",
    summary: "Finish the acceptance checklist.",
    refs: [{ kind: "decision", id: DECISION, workspaceId: WORKSPACE }],
};

const wrappers: VueWrapper[] = [];

function mountPopover(onSelect = vi.fn<() => void>()) {
    const wrapper = mount(EntityPeekPopover, {
        props: { refValue, projection },
        slots: {
            default: () =>
                h(
                    "button",
                    {
                        type: "button",
                        "data-testid": "calendar-event-trigger",
                        onClick: onSelect,
                    },
                    "Calendar event",
                ),
        },
        global: { plugins: [i18n] },
        attachTo: document.body,
    });
    wrappers.push(wrapper);
    return wrapper;
}

function keydown(element: Element, key: string, shiftKey = false): KeyboardEvent {
    const event = new KeyboardEvent("keydown", {
        key,
        shiftKey,
        bubbles: true,
        cancelable: true,
    });
    element.dispatchEvent(event);
    return event;
}

function pointerEnter(element: HTMLElement): void {
    const event = new Event("pointerenter", { bubbles: true, cancelable: true });
    Object.defineProperty(event, "pointerType", { value: "mouse" });
    element.dispatchEvent(event);
}

afterEach(() => {
    for (const wrapper of wrappers.splice(0)) wrapper.unmount();
    vi.useRealTimers();
});

describe("EntityPeekPopover", () => {
    it("keeps focus on the caller button, lets Tab reach links, and Escape restores focus", async () => {
        vi.useFakeTimers();
        const wrapper = mountPopover();
        const trigger = wrapper.get('[data-testid="calendar-event-trigger"]');

        expect(trigger.element.tagName).toBe("BUTTON");
        expect(trigger.find("a").exists()).toBe(false);

        (trigger.element as HTMLElement).focus();
        await flushPromises();

        const preview = wrapper.get('[data-testid="entity-peek-popover"]');
        const links = preview.findAll("a[data-entity-link]");
        expect(preview.text()).toContain("Ship the release gate");
        expect(preview.text()).not.toContain("打开");
        expect(links.map((link) => link.attributes("href"))).toEqual([
            `/workbench/${WORKSPACE}/tasks?focus=task:${TASK}`,
            `/workbench/${WORKSPACE}/decisions?focus=decision:${DECISION}`,
        ]);
        // Enter/Space must keep operating on the button that owns the action.
        expect(document.activeElement).toBe(trigger.element);

        keydown(trigger.element, "Tab");
        expect(document.activeElement).toBe(links[0]!.element);
        keydown(links[0]!.element, "Tab");
        expect(document.activeElement).toBe(links[1]!.element);

        keydown(links[0]!.element, "Tab", true);
        keydown(links[1]!.element, "Escape");
        await nextTick();
        await vi.runOnlyPendingTimersAsync();
        await nextTick();

        expect(wrapper.find('[data-testid="entity-peek-popover"]').exists()).toBe(false);
        expect(document.activeElement).toBe(trigger.element);
    });

    it("keeps hover preview and caller-owned button behavior without nesting anchors", async () => {
        const onSelect = vi.fn<() => void>();
        const wrapper = mountPopover(onSelect);
        const trigger = wrapper.get('[data-testid="calendar-event-trigger"]');

        pointerEnter(trigger.element as HTMLElement);
        await nextTick();
        expect(wrapper.find('[data-testid="entity-peek-popover"]').exists()).toBe(true);
        expect(onSelect).not.toHaveBeenCalled();
        expect(trigger.attributes("aria-expanded")).toBe("true");

        (trigger.element as HTMLElement).click();
        await flushPromises();
        await nextTick();
        await flushPromises();

        expect(onSelect).toHaveBeenCalledTimes(1);
        expect(trigger.find("a").exists()).toBe(false);
        await vi.waitFor(() => {
            expect(wrapper.find('[data-testid="entity-peek-popover"]').exists()).toBe(false);
        });
    });

    it("closes from the last link with Tab and returns focus to the caller button", async () => {
        vi.useFakeTimers();
        const wrapper = mountPopover();
        const trigger = wrapper.get('[data-testid="calendar-event-trigger"]');
        (trigger.element as HTMLElement).focus();
        await flushPromises();
        const links = wrapper
            .get('[data-testid="entity-peek-popover"]')
            .findAll("a[data-entity-link]");
        const after = document.createElement("button");
        after.type = "button";
        after.textContent = "After event";
        document.body.append(after);

        keydown(trigger.element, "Tab");
        expect(document.activeElement).toBe(links[0]!.element);
        keydown(links[0]!.element, "Tab");
        expect(document.activeElement).toBe(links[1]!.element);
        keydown(links[1]!.element, "Tab");
        await flushPromises();

        expect(wrapper.find('[data-testid="entity-peek-popover"]').exists()).toBe(false);
        expect(document.activeElement).toBe(after);
    });

    it("does not prevent default on Enter/Space for the caller button", async () => {
        const wrapper = mountPopover();
        const trigger = wrapper.get('[data-testid="calendar-event-trigger"]');
        (trigger.element as HTMLElement).focus();
        await flushPromises();

        const enter = keydown(trigger.element, "Enter");
        expect(enter.defaultPrevented).toBe(false);

        const space = keydown(trigger.element, " ");
        expect(space.defaultPrevented).toBe(false);
    });
});
