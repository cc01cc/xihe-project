import { afterEach, describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { createMemoryHistory, createRouter } from "vue-router";
import { i18n as sourceI18n } from "../../i18n";
import NotFoundView from "../NotFoundView.vue";

const messages = {
    "zh-Hans": sourceI18n.global.getLocaleMessage("zh-Hans"),
    en: sourceI18n.global.getLocaleMessage("en"),
};

function mountView(locale: "zh-Hans" | "en" = "zh-Hans") {
    const i18n = createI18n({ legacy: false, locale, messages });
    const router = createRouter({
        history: createMemoryHistory(),
        routes: [{ path: "/", component: { template: "<div />" } }],
    });
    const wrapper = mount(NotFoundView, {
        global: {
            plugins: [i18n, router],
            stubs: { RouterLink: { template: "<a data-router-link><slot /></a>" } },
        },
    });
    return { wrapper, i18n };
}

describe("D-02 NotFoundView", () => {
    afterEach(() => {
        document.documentElement.lang = "zh-Hans";
    });

    it("渲染 404 标题、说明和两个出口", () => {
        const { wrapper } = mountView();
        const card = wrapper.get('[data-testid="not-found"]');
        expect(card.text()).toContain("页面不存在");
        expect(card.text()).toContain("这个地址没有对应的页面");
        expect(card.text()).toContain("回工作台");
        expect(card.text()).toContain("回上一页");
        expect(card.get("[data-router-link]").text()).toBe("回工作台");
        wrapper.unmount();
    });

    it("英文界面整页不夹带中文字样", () => {
        const { wrapper } = mountView("en");
        const card = wrapper.get('[data-testid="not-found"]');
        expect(card.text()).toContain("Page not found");
        expect(card.text()).toContain("There is no page at this address");
        expect(card.text()).toContain("Back to Workbench");
        expect(card.text()).toContain("Go back");
        expect(card.text()).not.toMatch(/[\u4e00-\u9fff]/);
        expect(card.get("[data-router-link]").text()).toBe("Back to Workbench");
        wrapper.unmount();
    });

    it("中文界面接入板块后不出现英文 fallback", () => {
        const { wrapper } = mountView("zh-Hans");
        const card = wrapper.get('[data-testid="not-found"]');
        expect(card.text()).not.toContain("Page not found");
        expect(card.find("#not-found-body").exists()).toBe(true);
        wrapper.unmount();
    });

    it("同一实例切换 locale 后，404 全部文案随之更新", async () => {
        const { wrapper, i18n } = mountView("zh-Hans");
        const card = wrapper.get('[data-testid="not-found"]');
        expect(card.text()).toContain("页面不存在");

        i18n.global.locale.value = "en";
        await wrapper.vm.$nextTick();
        expect(card.text()).toContain("Page not found");
        expect(card.text()).not.toMatch(/[\u4e00-\u9fff]/);

        i18n.global.locale.value = "zh-Hans";
        await wrapper.vm.$nextTick();
        expect(card.text()).toContain("页面不存在");
        expect(card.text()).not.toContain("Page not found");
        wrapper.unmount();
    });
});
