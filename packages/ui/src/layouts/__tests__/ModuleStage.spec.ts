import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { createMemoryHistory, createRouter } from "vue-router";
import { i18n } from "../../i18n";
import ModuleStage from "../../layouts/ModuleStage.vue";

describe("ModuleStage (PLAN-0762 T2.2)", () => {
    it("renders one module inside the stage container", async () => {
        const router = createRouter({
            history: createMemoryHistory(),
            routes: [
                {
                    path: "/workbench/:workspaceId",
                    component: { template: "<div />" },
                },
            ],
        });
        await router.push("/workbench/workspace-1");
        await router.isReady();
        const wrapper = mount(ModuleStage, {
            global: {
                plugins: [router, i18n],
            },
            slots: { default: "<div data-testid='slot-child'>module</div>" },
        });
        expect(wrapper.find('[data-testid="module-stage"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="slot-child"]').text()).toBe("module");
        // 舞台的职责只有一条：flex 子项 + min-h-0，让模块拿到剩余高度；不接管模块内部布局。
        const classes = wrapper.get('[data-testid="module-stage"]').classes();
        expect(classes).toContain("flex-1");
        expect(classes).toContain("min-h-0");
    });

    it("adds the mobile global exit header for every instance module without its own exit", async () => {
        const router = createRouter({
            history: createMemoryHistory(),
            routes: [
                { path: "/calendar", component: { template: "<div />" } },
                { path: "/notifications", component: { template: "<div />" } },
                { path: "/members", component: { template: "<div />" } },
                { path: "/resources/credentials", component: { template: "<div />" } },
                { path: "/scheduled-tasks", component: { template: "<div />" } },
                { path: "/settings", component: { template: "<div />" } },
            ],
        });
        await router.push("/calendar");
        await router.isReady();
        const wrapper = mount(ModuleStage, {
            global: {
                plugins: [router, i18n],
            },
            slots: { default: "<div data-testid='slot-child'>module</div>" },
        });

        const header = wrapper.get('[data-testid="mobile-module-exits"]');
        expect(header.exists()).toBe(true);
        expect(wrapper.get('[data-testid="mobile-module-home"]').attributes("href")).toBe(
            "/workspace",
        );
        expect(wrapper.find('[data-testid="mobile-module-menu"]').exists()).toBe(true);

        for (const path of [
            "/notifications",
            "/members",
            "/resources/credentials",
            "/scheduled-tasks",
        ]) {
            await router.push(path);
            await wrapper.vm.$nextTick();
            expect(wrapper.find('[data-testid="mobile-module-exits"]').exists()).toBe(true);
        }

        await router.push("/settings");
        await wrapper.vm.$nextTick();
        expect(wrapper.find('[data-testid="mobile-module-exits"]').exists()).toBe(false);
    });
});
