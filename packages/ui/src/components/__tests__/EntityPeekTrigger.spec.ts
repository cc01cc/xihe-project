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
    router?: Awaited<ReturnType<typeof createTestRouter>>,
) {
    const wrapper = mount(EntityPeekTrigger, {
        props: { refValue, projection: value, label: "Preview task" },
        global: { plugins: router ? [i18n, router] : [i18n] },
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

function keydown(element: HTMLElement, key: string, shiftKey = false): KeyboardEvent {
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

afterEach(() => {
    for (const wrapper of wrappers.splice(0)) wrapper.unmount();
    vi.useRealTimers();
});

describe("EntityPeekTrigger", () => {
    it("keeps a real href and opens the shared preview on hover", async () => {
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

        dispatchPointer(trigger.element as HTMLElement, "pointerleave", preview.element);
        expect(wrapper.find('[data-testid="entity-peek-popover"]').exists()).toBe(true);
        dispatchPointer(preview.element as HTMLElement, "pointerleave", document.body);
        await vi.advanceTimersByTimeAsync(150);
        await nextTick();
        expect(wrapper.find('[data-testid="entity-peek-popover"]').exists()).toBe(false);
    });

    it("opens from keyboard focus, keeps links tabbable in order, and Escape restores the trigger", async () => {
        vi.useFakeTimers();
        const wrapper = mountTrigger({ kind: "task", id: TASK, workspaceId: WORKSPACE });
        const trigger = wrapper.get("[data-entity-peek-trigger]");

        (trigger.element as HTMLElement).focus();
        await flushPromises();

        const preview = wrapper.get('[data-testid="entity-peek-popover"]');
        const links = preview.findAll("a[data-entity-link]");
        expect(links.map((link) => link.attributes("href"))).toEqual([
            `/workbench/${WORKSPACE}/tasks?focus=task:${TASK}`,
            `/workbench/${WORKSPACE}/decisions?focus=decision:${DECISION}`,
            `/workbench/${WORKSPACE}/tasks?focus=task:${TASK}`,
        ]);
        expect(links.every((link) => link.attributes("tabindex") !== "-1")).toBe(true);
        expect(document.activeElement).toBe(links[0]!.element);

        keydown(links[0]!.element as HTMLElement, "Tab", true);
        expect(document.activeElement).toBe(links.at(-1)!.element);
        keydown(links.at(-1)!.element as HTMLElement, "Tab");
        expect(document.activeElement).toBe(links[0]!.element);

        keydown(links[0]!.element as HTMLElement, "Escape");
        await nextTick();
        await vi.runOnlyPendingTimersAsync();
        await nextTick();
        expect(wrapper.find('[data-testid="entity-peek-popover"]').exists()).toBe(false);
        expect(document.activeElement).toBe(trigger.element);
    });

    it("keeps related refs as native links and routes their Enter activation", async () => {
        const router = await createTestRouter();
        const wrapper = mountTrigger(
            { kind: "task", id: TASK, workspaceId: WORKSPACE },
            projection(),
            router,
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

        const enter = keydown(relatedLink.element as HTMLElement, "Enter");
        expect(enter.defaultPrevented).toBe(false);
        // jsdom does not synthesize an anchor's native Enter activation; invoke the same
        // native click path after verifying the key is not intercepted by the preview.
        (relatedLink.element as HTMLAnchorElement).click();
        await flushPromises();
        expect(router.currentRoute.value.fullPath).toBe(
            `/workbench/${WORKSPACE}/decisions?focus=decision:${DECISION}`,
        );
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
        wrapper.unmount();
        wrappers.splice(wrappers.indexOf(wrapper), 1);
    });
});
