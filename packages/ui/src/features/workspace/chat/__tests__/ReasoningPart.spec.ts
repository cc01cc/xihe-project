import { describe, it, expect } from "vitest";
import { mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import ReasoningPart from "../components/parts/ReasoningPart.vue";

/**
 * 2026-11-04 用户裁定（DSH 式过程渲染，Step 1）：推理行不再是 `<details>`，而是与思考/工具
 * 调用/refusal 同一条单行可折叠 chip —— 折叠行有 label + 首行摘要，全文只在展开后渲染。
 */
const i18n = createI18n({
    legacy: false,
    locale: "zh",
    messages: {
        zh: { chat: { reasoning: "思考", followUpStatusCancelled: "已取消" } },
    },
});

function mountPart(
    content: string,
    actor?: { name: string; initials: string; kind?: "HUMAN" | "AGENT"; principalId?: string },
    extra: Record<string, unknown> = {},
) {
    return mount(ReasoningPart, {
        props: { content, actor, ...extra },
        global: { plugins: [i18n] },
    });
}

describe("ReasoningPart", () => {
    it("collapsed by default: label + first-line summary, full body not rendered", () => {
        const wrapper = mountPart("line one\nline two");
        expect(wrapper.text()).toContain("思考");
        expect(wrapper.text()).toContain("line one");
        // 折叠态只渲染摘要行，不渲染全文。
        expect(wrapper.text()).not.toContain("line two");
        expect(
            wrapper.get("[data-testid='process-reasoning']").attributes("data-process-kind"),
        ).toBe("reasoning");
    });

    it("expands on click to render the full content", async () => {
        const wrapper = mountPart("line one\nline two");
        const toggle = wrapper.get('[data-testid="process-row-toggle"]');
        expect(toggle.attributes("aria-expanded")).toBe("false");

        await toggle.trigger("click");
        expect(toggle.attributes("aria-expanded")).toBe("true");
        expect(wrapper.text()).toContain("line two");
    });

    it("renders the expanded body as Markdown and normalizes heading spacing", async () => {
        const wrapper = mountPart("##推理标题\n\n**重点**");
        await wrapper.get('[data-testid="process-row-toggle"]').trigger("click");

        expect(wrapper.get(".xihe-chat-markdown").exists()).toBe(true);
        expect(wrapper.get("h2").text()).toBe("推理标题");
        expect(wrapper.get("strong").text()).toBe("重点");
    });

    it("does not treat a 4-space indented fence as code and still normalizes later headings", async () => {
        const wrapper = mountPart("    ```\n    ## 缩进代码\n\n##推理标题");
        await wrapper.get('[data-testid="process-row-toggle"]').trigger("click");

        expect(wrapper.get("h2").text()).toBe("推理标题");
    });

    it("renders empty content without crashing", () => {
        const wrapper = mountPart("");
        expect(wrapper.find('[data-testid="process-reasoning"]').exists()).toBe(true);
    });

    it("uses a run-state summary instead of a partial cancelled token", () => {
        const wrapper = mountPart("The", undefined, {
            runStatus: "cancelled",
            terminalOutcome: "cancelled",
        });

        expect(wrapper.get('[data-testid="process-row-summary"]').text()).toBe("已取消");
        expect(wrapper.text()).not.toContain("The");
        // 取消的 token 流不完整：既不渲染正文，也不提供“展开看残缺内容”的入口。
        expect(wrapper.find('[data-testid="process-row-toggle"]').attributes("aria-expanded")).toBe(
            undefined,
        );
        expect(wrapper.find('[data-testid="process-row-chevron"]').exists()).toBe(false);
        expect(
            wrapper.get('[data-testid="process-reasoning"]').attributes("data-process-kind"),
        ).toBe("reasoning");
    });

    it("does not expose a partial reasoning body after the run is interrupted", () => {
        const wrapper = mountPart("User asks: partial token", undefined, {
            runStatus: "interrupted",
        });
        expect(wrapper.get('[data-testid="process-row-summary"]').text()).toBe("已取消");
        expect(wrapper.text()).not.toContain("User asks");
    });

    it("renders the actor badge when an actor is given (BL-286)", () => {
        // 推理行必须和 thinking/tool 行一样带 actor —— 它曾是唯一丢 actor 的过程行。
        const wrapper = mountPart("推理内容", {
            name: "Alpha",
            initials: "AL",
            kind: "AGENT",
            principalId: "participant-alpha",
        });
        const row = wrapper.get('[data-testid="process-reasoning"]');
        expect(row.attributes("data-has-actor")).toBe("true");
        const actor = wrapper.get('[data-testid="process-row-actor"]');
        expect(actor.text()).toContain("Alpha");
        expect(actor.attributes("data-actor-principal-id")).toBe("participant-alpha");
        expect(actor.attributes("data-actor-kind")).toBe("AGENT");
    });

    it("renders no actor badge without an actor (single-subject thread, BL-286)", () => {
        const wrapper = mountPart("推理内容");
        expect(wrapper.find('[data-testid="process-row-actor"]').exists()).toBe(false);
        expect(
            wrapper.get('[data-testid="process-reasoning"]').attributes("data-has-actor"),
        ).toBeUndefined();
    });
});
