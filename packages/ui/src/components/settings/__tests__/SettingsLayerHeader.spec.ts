import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import type { SettingsLayer } from "../../../lib/settingsIa";
import SettingsLayerHeader from "../SettingsLayerHeader.vue";

// 层标题 + 面包屑模板是两层归一的单点实现，这里按
// design.md §6「面包屑」V10 判据断言（模板 /^设置 (实例|用户)层(.+)?$/、
// 末段 aria-current="page"、父级「设置」可点）。未挂 router 插件时 router-link 渲染
// 为未解析元素，to 以原生属性断言。
//  + （2026-11-11）：面包屑改由 vendor `Breadcrumb` 组件族渲染，
// 分隔符从 `" › "` 文本换成 `BreadcrumbSeparator` 的 `ChevronRight` 图标 ⇒ 断言不再盯着
// 那个字符，改为盯**可寻址性 + 段序 + aria 语义**（`settings-breadcrumb` testid /
// `aria-label` / 唯一 `aria-current="page"` / 根链接目标），文字与段序一字不改。
const messages = {
    "zh-CN": {
        settings: {
            domainLogging: "日志设置",
            ia: {
                breadcrumbRoot: "设置",
                breadcrumbLabel: "面包屑",
                // 组件 :aria-label="t('settings.ia.headerLabel')" 用到的键，夹具漏配
                // ⇒ 8 条用例全在 expectNoRawI18nKey 上红（产品键在 i18n/index.ts:2436 存在）。
                headerLabel: "设置区页头",
                layerInstance: "实例配置",
                layerUser: "用户配置",
                layerWorkspaceDefault: "工作区默认配置",
                layerInstanceShort: "实例层",
                layerUserShort: "用户层",
            },
        },
    },
};

type HeaderProps = {
    layer: SettingsLayer;
    domain?: string;
    summary?: string;
    /**
     * 已退役的 `trail` prop：组件不再声明它，挂载时落进 attrs。
     * 这里的用例正是要证「传了也不会渲染面包屑 / 动态 trail」。
     */
    trail?: readonly { label: string; to?: string }[];
};

function mountHeader(props: HeaderProps, slot = "") {
    const i18n = createI18n({ legacy: false, locale: "zh-CN", messages });
    return mount(SettingsLayerHeader, {
        global: { plugins: [i18n] },
        props,
        slots: slot ? { default: slot } : {},
    });
}

describe("SettingsLayerHeader", () => {
    it("renders only the layer h1 when no domain is supplied", () => {
        const wrapper = mountHeader({ layer: "instance" });
        expect(wrapper.get('[data-testid="settings-layer-title"]').text()).toBe("实例配置");
        expect(wrapper.find('[data-testid="settings-domain-title"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="settings-breadcrumb"]').exists()).toBe(false);
    });

    it("shows a non-config domain as plain header text, not a breadcrumb", () => {
        const wrapper = mountHeader({ layer: "user", domain: "智能体绑定" });
        expect(wrapper.get('[data-testid="settings-domain-title"]').text()).toBe("智能体绑定");
        expect(wrapper.find('[data-testid="settings-breadcrumb"]').exists()).toBe(false);
        expect(wrapper.find('[aria-current="page"]').exists()).toBe(false);
    });

    it("does not duplicate config domains already titled by the page body", () => {
        const wrapper = mountHeader({ layer: "user", domain: "日志设置" });
        expect(wrapper.find('[data-testid="settings-domain-title"]').exists()).toBe(false);
    });

    it("stays non-sticky, keeps the border and renders summary + slot", () => {
        const wrapper = mountHeader({ layer: "user", summary: "3 个域" }, "<p>slot 内容</p>");
        expect(wrapper.find("header").classes()).not.toContain("sticky");
        expect(wrapper.find("header").classes()).toContain("border-b");
        expect(wrapper.get('[data-testid="settings-layer-title"]').text()).toBe("用户配置");
        expect(wrapper.text()).toContain("3 个域");
        expect(wrapper.text()).toContain("slot 内容");
    });

    it.each([
        ["instance", "实例配置"],
        ["user", "用户配置"],
        ["workspace-default", "工作区默认配置"],
    ] as const)("layer %s uses its own title", (layer, title) => {
        const wrapper = mountHeader({ layer, domain: "日志与追踪" });
        expect(wrapper.get('[data-testid="settings-layer-title"]').text()).toBe(title);
    });

    it("retires breadcrumb separators and the dynamic trail prop", () => {
        const wrapper = mountHeader({
            layer: "instance",
            trail: [
                { label: "智能体主体", to: "/settings/instance/agent-principals" },
                { label: "Coder" },
            ],
        });
        expect(wrapper.find('[data-testid="settings-breadcrumb"]').exists()).toBe(false);
        expect(wrapper.findAll('[data-slot="breadcrumb-separator"]')).toHaveLength(0);
        expect(wrapper.find("router-link").exists()).toBe(false);
        expect(wrapper.text()).not.toContain("智能体主体");
    });
});
