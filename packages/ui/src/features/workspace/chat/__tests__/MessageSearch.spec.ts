import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import MessageSearch from "../components/MessageSearch.vue";

const i18n = createI18n({
    legacy: false,
    locale: "zh-Hans",
    messages: {
        "zh-Hans": {
            chat: {
                searchMessages: "搜索消息",
                searchPlaceholder: "搜索消息…",
            },
            sidebar: {
                clearSearch: "清除搜索",
            },
            common: {
                closeSearch: "关闭搜索",
            },
        },
    },
});

function mountSearch(modelValue = "") {
    return mount(MessageSearch, {
        props: { modelValue },
        global: { plugins: [i18n] },
    });
}

describe("MessageSearch — E2 单一关闭入口", () => {
    it("无查询时只保留关闭按钮，不渲染原生 search 清空 X", () => {
        const wrapper = mountSearch();
        const input = wrapper.get('[data-testid="message-search-input"]');

        expect(input.attributes("type")).toBe("text");
        expect(wrapper.find('[data-testid="message-search-clear"]').exists()).toBe(false);
        expect(wrapper.findAll("button")).toHaveLength(1);
        expect(wrapper.get('[data-testid="message-search-close"]').attributes("aria-label")).toBe(
            "关闭搜索",
        );
    });

    it("有查询时才显示清空按钮；清空与关闭语义分离", async () => {
        const wrapper = mountSearch("Alpha");

        expect(wrapper.findAll("button")).toHaveLength(2);
        expect(wrapper.get('[data-testid="message-search-clear"]').attributes("aria-label")).toBe(
            "清除搜索",
        );
        expect(wrapper.get('[data-testid="message-search-close"]').attributes("aria-label")).toBe(
            "关闭搜索",
        );

        await wrapper.get('[data-testid="message-search-clear"]').trigger("click");
        expect(wrapper.emitted("update:modelValue")?.at(-1)).toEqual([""]);
        expect(wrapper.emitted("close")).toBeUndefined();
    });

    it("Esc 关闭搜索，关闭按钮也只发出 close", async () => {
        const wrapper = mountSearch("Alpha");

        await wrapper.get('[data-testid="message-search-input"]').trigger("keydown", {
            key: "Escape",
        });
        await wrapper.get('[data-testid="message-search-close"]').trigger("click");

        expect(wrapper.emitted("close")).toHaveLength(2);
    });
});
