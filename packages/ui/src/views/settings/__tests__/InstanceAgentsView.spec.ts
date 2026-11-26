import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";

import { i18n } from "../../../i18n";
import InstanceAgentsView from "../InstanceAgentsView.vue";

/**
 * task-91：平台智能体的**新家**是宿主页 `views/settings/InstanceAgentsView.vue`。
 *
 * <p>本文件只钉「宿主真的挂了那个面板，且标题不是裸键」；面板自己的取数/写门判据在
 * `components/settings/__tests__/InstanceAgentsPanel.spec.ts`。分工与
 * `components/resources/__tests__/source-column-absence.spec.ts` 同形 —— 不重复钉面板内部。</p>
 */
describe("InstanceAgentsView（平台智能体落点，task-91）", () => {
    it("挂载既有面板，标题是实文案而不是裸 i18n 键", () => {
        const wrapper = mount(InstanceAgentsView, {
            global: { plugins: [i18n], stubs: { InstanceAgentsPanel: true } },
        });
        expect(wrapper.get('[data-testid="settings-instance-agents-title"]').text()).toBe(
            "平台智能体",
        );
        expect(wrapper.findComponent({ name: "InstanceAgentsPanel" }).exists()).toBe(true);
        wrapper.unmount();
    });

    it("层级差异可读：实例层计数带限定词，并说明工作区可绑定主体含个人智能体（task-1128）", () => {
        const wrapper = mount(InstanceAgentsView, {
            global: { plugins: [i18n], stubs: { InstanceAgentsPanel: true } },
        });
        const scope = wrapper.get('[data-testid="settings-instance-agents-scope"]').text();
        expect(scope).toContain("实例层平台智能体");
        expect(scope).toContain("个人智能体");
        expect(scope).toContain("工作区");
        expect(scope).toContain("两个数字范围不同");

        const count = i18n.global.t("settings.platformAgentScope.count", { count: 0 });
        expect(count).toContain("平台智能体");
        expect(count).toContain("实例层");
        expect(count).not.toBe("0 个智能体");
        wrapper.unmount();
    });

    /**
     * task-1168（裁定 a，D-1540 ①）：实例层主体不参与工作区绑定。
     *
     * <p>改前本页只讲「两个计数范围不同」，读者仍会以为实例主体可以绑到工作区；
     * 这条断言把「不参与绑定」钉成页面上的可见事实。</p>
     */
    it("页面明确写出「实例层主体不参与工作区绑定」（task-1168）", () => {
        const wrapper = mount(InstanceAgentsView, {
            global: { plugins: [i18n], stubs: { InstanceAgentsPanel: true } },
        });
        const note = wrapper.get('[data-testid="settings-instance-agents-binding-scope"]').text();
        expect(note).toContain("实例层平台智能体");
        expect(note).toContain("不参与工作区绑定");
        wrapper.unmount();
    });
});
