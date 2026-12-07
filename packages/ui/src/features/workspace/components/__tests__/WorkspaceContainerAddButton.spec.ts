import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { i18n as sourceI18n } from "../../../../i18n";
import WorkspaceContainerAddButton from "../WorkspaceContainerAddButton.vue";

const i18n = createI18n({
    legacy: false,
    locale: "en",
    messages: {
        en: {
            workspace: {
                containerPlusNew: sourceI18n.global.t(
                    "workspace.containerPlusNew",
                    {},
                    { locale: "en-US" },
                ),
                dockTabOpen: "Open",
            },
        },
    },
});

/**
 * 容器页签行的「+」现在是**新建空白页签**，panel picker 在空白页签内部完成。
 * 两个容器必须共用同一个组件，且都只发出 create —— 写入布局仍归调用方。
 */
function mountButton(containerId: "main" | "right" = "main", extra: Record<string, unknown> = {}) {
    return mount(WorkspaceContainerAddButton, {
        props: { containerId, ...extra },
        global: { plugins: [i18n] },
    });
}

describe("WorkspaceContainerAddButton（task-140 / D-1907 rev7）", () => {
    it.each(["main", "right"] as const)("触发按钮 testid 与 aria-label：%s", (containerId) => {
        const wrapper = mountButton(containerId);
        const trigger = wrapper.get(`[data-testid="workspace-container-plus-${containerId}"]`);

        expect(trigger.attributes("type")).toBe("button");
        expect(trigger.attributes("aria-label")).toBe("New tab: choose a panel type");
    });

    it.each(["main", "right"] as const)("点击只发出 create：%s", async (containerId) => {
        const wrapper = mountButton(containerId);
        await wrapper
            .get(`[data-testid="workspace-container-plus-${containerId}"]`)
            .trigger("click");

        expect(wrapper.emitted("create")).toEqual([[]]);
        // 面板选择发生在空白页签内部，本按钮不再消费 entries / select。
        expect(wrapper.find('[role="menu"]').exists()).toBe(false);
        expect(wrapper.emitted("select")).toBeUndefined();
    });

    it("disabled 时触发按钮不可点（上限/只读容器由调用方决定）", () => {
        const wrapper = mountButton("right", { disabled: true });

        expect(
            wrapper.get('[data-testid="workspace-container-plus-right"]').attributes("disabled"),
        ).toBeDefined();
    });
});
