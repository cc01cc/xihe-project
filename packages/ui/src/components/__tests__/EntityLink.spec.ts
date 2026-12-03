import { flushPromises, mount } from "@vue/test-utils";
import { describe, expect, it } from "vitest";
import { createMemoryHistory, createRouter } from "vue-router";

import EntityLink from "../EntityLink.vue";

const WORKSPACE = "11111111-1111-4111-8111-111111111111";
const TASK = "22222222-2222-4222-8222-222222222222";
const EXPECTED = `/workbench/${WORKSPACE}/tasks?focus=task:${TASK}`;

async function mountLink() {
    const router = createRouter({
        history: createMemoryHistory(),
        routes: [{ path: "/:pathMatch(.*)*", component: { template: "<div />" } }],
    });
    await router.push("/");
    await router.isReady();
    const wrapper = mount(EntityLink, {
        props: {
            refValue: { kind: "task", id: TASK, workspaceId: WORKSPACE },
        },
        slots: { default: "Open task" },
        global: { plugins: [router] },
    });
    return { wrapper, router };
}

describe("EntityLink", () => {
    it("keeps a real href while routing same-tab clicks through the SPA", async () => {
        const { wrapper, router } = await mountLink();
        const link = wrapper.get("a");
        expect(link.attributes("href")).toBe(EXPECTED);

        const event = new MouseEvent("click", {
            bubbles: true,
            cancelable: true,
            button: 0,
        });
        expect(link.element.dispatchEvent(event)).toBe(false);
        expect(event.defaultPrevented).toBe(true);
        await flushPromises();
        expect(router.currentRoute.value.fullPath).toBe(EXPECTED);
        wrapper.unmount();
    });

    it("does not steal modified clicks, so the browser can open a new tab", async () => {
        const { wrapper, router } = await mountLink();
        const event = new MouseEvent("click", {
            bubbles: true,
            cancelable: true,
            button: 0,
            ctrlKey: true,
        });
        const link = wrapper.get("a").element;
        let componentPreventedDefault = true;
        const suppressJsdomNavigation = (bubbled: Event): void => {
            componentPreventedDefault = bubbled.defaultPrevented;
            bubbled.preventDefault();
        };
        link.parentElement!.addEventListener("click", suppressJsdomNavigation);

        link.dispatchEvent(event);
        expect(componentPreventedDefault).toBe(false);
        expect(router.currentRoute.value.fullPath).toBe("/");
        wrapper.unmount();
    });
});
