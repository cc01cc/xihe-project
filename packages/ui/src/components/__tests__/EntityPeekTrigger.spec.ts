import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import { afterEach, describe, expect, it, vi } from "vitest";
import { nextTick } from "vue";
import { createMemoryHistory, createRouter } from "vue-router";

import { i18n } from "../../i18n";
import EntityPeekTrigger from "../EntityPeekTrigger.vue";
import type { EntityRef } from "../../lib/entityRoutes";
import type { EntityPeekProjection } from "../../lib/entityPeek";

const WORKSPACE = "11111111-1111-4111-8111-111111111111";
const TASK = "22222222-2222-4222-8222-222222222222";
const DECISION = "33333333-3333-4333-8333-333333333333";

function projection(overrides: Partial<EntityPeekProjection> = {}): EntityPeekProjection {
    return {
        kind: "task",
        id: TASK,
        workspaceId: WORKSPACE,
        title: "Ship the release gate",
        subtitle: "task-7",
        statusLabel: "In progress",
        summary: "Finish the acceptance checklist.",
        refs: [{ kind: "decision", id: DECISION, workspaceId: WORKSPACE }],
        ...overrides,
    };
}

const wrappers: VueWrapper[] = [];

function mountTrigger(
    refValue: EntityRef,
    value: EntityPeekProjection | null = projection(),
    options: {
        router?: Awaited<ReturnType<typeof createTestRouter>>;
        slots?: Record<string, string>;
    } = {},
) {
    const wrapper = mount(EntityPeekTrigger, {
        props: { refValue, projection: value, label: "Preview task" },
        slots: options.slots,
        global: { plugins: options.router ? [i18n, options.router] : [i18n] },
        attachTo: document.body,
    });
    wrappers.push(wrapper);
    return wrapper;
}

async function createTestRouter() {
    const router = createRouter({
        history: createMemoryHistory(),
        routes: [{ path: "/:pathMatch(.*)*", component: { template: "<div />" } }],
    });
    await router.push("/");
    await router.isReady();
    return router;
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

function dispatchPointer(
    element: HTMLElement,
    type: "pointerenter" | "pointerleave",
    relatedTarget: EventTarget | null = null,
): void {
    const event = new Event(type, { bubbles: true, cancelable: true });
    Object.defineProperties(event, {
        pointerType: { value: "mouse" },
        relatedTarget: { value: relatedTarget },
    });
    element.dispatchEvent(event);
}

/** Adds a surrounding Tab stop so leaving the preview has a real destination. */
function mountNeighbours(wrapper: VueWrapper): { back: HTMLButtonElement; forward: HTMLElement } {
    const back = document.createElement("button");
    back.type = "button";
    back.textContent = "Before";
    const forward = document.createElement("a");
    forward.href = "#after-peek";
    forward.textContent = "After";
    wrapper.element.parentElement?.insertBefore(back, wrapper.element);
    wrapper.element.parentElement?.append(forward);
    return { back, forward };
}

function previewLinks(wrapper: VueWrapper) {
    return wrapper.get('[data-testid="entity-peek-popover"]').findAll("a[data-entity-link]");
}

afterEach(() => {
    for (const wrapper of wrappers.splice(0)) wrapper.unmount();
    vi.useRealTimers();
});

describe("EntityPeekTrigger", () => {
    it("keeps a real href and opens the same preview on hover", async () => {
        vi.useFakeTimers();
        const wrapper = mountTrigger({ kind: "task", id: TASK, workspaceId: WORKSPACE });
        const trigger = wrapper.get("[data-entity-peek-trigger]");
        expect(trigger.element.tagName).toBe("A");
        expect(trigger.attributes("href")).toBe(`/workbench/${WORKSPACE}/tasks?focus=task:${TASK}`);

        dispatchPointer(trigger.element as HTMLElement, "pointerenter");
        await nextTick();
        const preview = wrapper.get('[data-testid="entity-peek-popover"]');
        expect(preview.text()).toContain("Ship the release gate");
        expect(preview.find('[data-testid="entity-peek"]').exists()).toBe(true);
        expect(document.activeElement).toBe(document.body);

        dispatchPointer(trigger.element as HTMLElement, "pointerleave", preview.element);
        expect(wrapper.find('[data-testid="entity-peek-popover"]').exists()).toBe(true);
        dispatchPointer(preview.element as HTMLElement, "pointerleave", document.body);
        await vi.advanceTimersByTimeAsync(150);
        await nextTick();
        expect(wrapper.find('[data-testid="entity-peek-popover"]').exists()).toBe(false);
        expect(document.activeElement).toBe(document.body);
    });

    it("opens on focus without stealing focus, enters links with Tab, and Escape restores the trigger", async () => {
        vi.useFakeTimers();
        const wrapper = mountTrigger({ kind: "task", id: TASK, workspaceId: WORKSPACE });
        const trigger = wrapper.get("[data-entity-peek-trigger]");
        const { back } = mountNeighbours(wrapper);

        (trigger.element as HTMLElement).focus();
        await flushPromises();

        const links = previewLinks(wrapper);
        expect(links.map((link) => link.attributes("href"))).toEqual([
            `/workbench/${WORKSPACE}/tasks?focus=task:${TASK}`,
            `/workbench/${WORKSPACE}/decisions?focus=decision:${DECISION}`,
            `/workbench/${WORKSPACE}/tasks?focus=task:${TASK}`,
        ]);
        expect(links.every((link) => link.attributes("tabindex") !== "-1")).toBe(true);
        // Focus stays on the trigger; the preview must not hijack Enter/Space.
        expect(document.activeElement).toBe(trigger.element);

        keydown(trigger.element, "Tab");
        expect(document.activeElement).toBe(links[0]!.element);
        keydown(links[0]!.element, "Tab");
        expect(document.activeElement).toBe(links[1]!.element);
        keydown(links[1]!.element, "Tab", true);
        expect(document.activeElement).toBe(links[0]!.element);
        keydown(links[0]!.element, "Tab", true);
        expect(document.activeElement).toBe(trigger.element);
        await vi.runOnlyPendingTimersAsync();
        await nextTick();
        expect(wrapper.find('[data-testid="entity-peek-popover"]').exists()).toBe(false);

        back.focus();
        expect(wrapper.find('[data-testid="entity-peek-popover"]').exists()).toBe(false);
        (trigger.element as HTMLElement).focus();
        await flushPromises();
        const reopened = previewLinks(wrapper);
        keydown(trigger.element, "Tab");
        expect(document.activeElement).toBe(reopened[0]!.element);
        keydown(reopened[0]!.element, "Escape");
        await nextTick();
        await vi.runOnlyPendingTimersAsync();
        await nextTick();
        expect(wrapper.find('[data-testid="entity-peek-popover"]').exists()).toBe(false);
        expect(document.activeElement).toBe(trigger.element);
    });

    it("leaves the preview with Tab instead of trapping FocusScope and never lands on body", async () => {
        vi.useFakeTimers();
        const wrapper = mountTrigger({ kind: "task", id: TASK, workspaceId: WORKSPACE });
        const trigger = wrapper.get("[data-entity-peek-trigger]");
        mountNeighbours(wrapper);

        (trigger.element as HTMLElement).focus();
        await flushPromises();
        const links = previewLinks(wrapper);

        keydown(trigger.element, "Tab");
        expect(document.activeElement).toBe(links[0]!.element);
        keydown(links[0]!.element, "Tab", true);
        expect(document.activeElement).toBe(trigger.element);
        expect(wrapper.find('[data-testid="entity-peek-popover"]').exists()).toBe(true);

        (document.activeElement as HTMLElement).blur();
        await nextTick();
        (trigger.element as HTMLElement).focus();
        await flushPromises();
        keydown(trigger.element, "Tab");
        const activeLinks = previewLinks(wrapper);
        keydown(activeLinks[0]!.element, "Tab");
        keydown(activeLinks[1]!.element, "Tab");
        expect(document.activeElement).toBe(activeLinks[2]!.element);
        keydown(activeLinks[2]!.element, "Tab");
        await flushPromises();
        expect(wrapper.find('[data-testid="entity-peek-popover"]').exists()).toBe(false);
        expect(document.activeElement).not.toBe(document.body);
        expect(document.activeElement?.textContent).toContain("After");
    });

    it("keeps related refs as native links and routes their Enter activation", async () => {
        const router = await createTestRouter();
        const wrapper = mountTrigger(
            { kind: "task", id: TASK, workspaceId: WORKSPACE },
            projection(),
            { router },
        );
        const trigger = wrapper.get("[data-entity-peek-trigger]");
        (trigger.element as HTMLElement).focus();
        await flushPromises();

        const relatedLink = wrapper.get(
            '[data-testid="entity-peek-popover"] a[href*="focus=decision"]',
        );
        expect(relatedLink.element.tagName).toBe("A");
        expect(relatedLink.attributes("href")).toBe(
            `/workbench/${WORKSPACE}/decisions?focus=decision:${DECISION}`,
        );

        const enter = keydown(relatedLink.element, "Enter");
        expect(enter.defaultPrevented).toBe(false);
        // jsdom does not synthesize an anchor's native Enter activation; invoke the same
        // native click path after verifying the key is not intercepted by the preview.
        (relatedLink.element as HTMLAnchorElement).click();
        await flushPromises();
        expect(router.currentRoute.value.fullPath).toBe(
            `/workbench/${WORKSPACE}/decisions?focus=decision:${DECISION}`,
        );
    });

    it("keeps modifier and non-primary clicks on the trigger on their native path", async () => {
        const router = await createTestRouter();
        const wrapper = mountTrigger(
            { kind: "task", id: TASK, workspaceId: WORKSPACE },
            projection(),
            { router },
        );
        const trigger = wrapper.get("[data-entity-peek-trigger]");
        expect(trigger.attributes("href")).toBe(`/workbench/${WORKSPACE}/tasks?focus=task:${TASK}`);

        const modified = new MouseEvent("click", {
            bubbles: true,
            cancelable: true,
            button: 0,
            ctrlKey: true,
        });
        trigger.element.dispatchEvent(modified);
        await flushPromises();
        expect(modified.defaultPrevented).toBe(false);
        expect(router.currentRoute.value.fullPath).toBe("/");

        const contextMenu = new MouseEvent("click", {
            bubbles: true,
            cancelable: true,
            button: 2,
        });
        trigger.element.dispatchEvent(contextMenu);
        expect(contextMenu.defaultPrevented).toBe(false);
        expect(router.currentRoute.value.fullPath).toBe("/");
    });

    it("supports a slot label while keeping the preview projection", () => {
        const wrapper = mount(EntityPeekTrigger, {
            props: {
                refValue: { kind: "decision", id: "decision-1", workspaceId: WORKSPACE },
                projection: projection({ kind: "decision", id: "decision-1", title: "Ruling" }),
            },
            slots: { default: "Ruling link" },
            global: { plugins: [i18n] },
            attachTo: document.body,
        });
        wrappers.push(wrapper);
        expect(wrapper.get("[data-entity-peek-trigger]").text()).toContain("Ruling link");
    });

    it("does not render a link for an unaddressable target", () => {
        const wrapper = mountTrigger({ kind: "task", id: "" }, null);
        expect(wrapper.find("[data-entity-peek-trigger]").exists()).toBe(true);
        expect(wrapper.find("a").exists()).toBe(false);
        expect(wrapper.text()).toContain("Preview task");
        wrapper.unmount();
        wrappers.splice(wrappers.indexOf(wrapper), 1);
    });
});
