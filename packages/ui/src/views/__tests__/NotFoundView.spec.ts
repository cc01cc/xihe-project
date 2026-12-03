import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { createMemoryHistory, createRouter } from "vue-router";
import { i18n as sourceI18n } from "../../i18n";
import NotFoundView from "../NotFoundView.vue";

const messages = {
    "zh-Hans": sourceI18n.global.getLocaleMessage("zh-Hans"),
};

function mountView() {
    const i18n = createI18n({ legacy: false, locale: "zh-Hans", messages });
    const router = createRouter({
        history: createMemoryHistory(),
        routes: [{ path: "/", component: { template: "<div />" } }],
    });
    return mount(NotFoundView, {
        global: {
            plugins: [i18n, router],
            stubs: { RouterLink: { template: "<a data-router-link><slot /></a>" } },
        },
    });
}

describe("D-02 NotFoundView", () => {
    it("渲染 404 标题、说明和两个出口", () => {
        const wrapper = mountView();
        const card = wrapper.get('[data-testid="not-found"]');
        expect(card.text()).toContain("页面不存在");
        expect(card.text()).toContain("这个地址没有对应的页面");
        expect(card.text()).toContain("回工作台");
        expect(card.text()).toContain("回上一页");
        expect(card.get("[data-router-link]").text()).toBe("回工作台");
        wrapper.unmount();
    });
});
