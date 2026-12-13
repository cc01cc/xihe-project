import { describe, it, expect, vi, beforeEach } from "vitest";
import { mount } from "@vue/test-utils";

// 夹具文案取自 `src/i18n/messages/` 的真实 zh-Hans 值（渲染里不许出现裸键）。
const copy = vi.hoisted(() => ({
    "chat.copy": "复制",
    "chat.copied": "已复制",
    "chat.apply": "应用",
}));

vi.mock("vue-i18n", () => ({
    useI18n: () => ({
        t: (key: string) => (copy as Record<string, string>)[key] ?? key,
    }),
}));

// the token component delegates highlighting to the shared singleton.
const highlightCodeBlock = vi.fn<(code: string) => Promise<string | null>>(async () => null);

vi.mock("@/composables/useShiki", () => ({
    highlightCodeBlock: (code: string) => highlightCodeBlock(code),
}));

/** Shiki dual-theme shaped output (defaultColor: false → both palettes as CSS custom props). */
const SHIKI_HTML =
    '<pre class="shiki" style="--shiki-light-bg:#ffffff;--shiki-dark-bg:#0d1117">' +
    '<code><span class="line" style="--shiki-light:#24292e;--shiki-dark:#e1e4e8">' +
    "const x = 1</span></code></pre>";

function tokenProps(code: string, lang = "typescript") {
    return { token: { lang, text: code } };
}

describe("CodeBlockToken", () => {
    beforeEach(() => {
        vi.clearAllMocks();
        highlightCodeBlock.mockImplementation(async (code: string) =>
            code === "boom" ? null : SHIKI_HTML,
        );
    });

    it("One path — every state change goes through the shared highlighter", async () => {
        const { default: CodeBlockToken } = await import("../components/tokens/CodeBlockToken.vue");
        const wrapper = mount(CodeBlockToken, { props: tokenProps("const a = 1") });
        await vi.dynamicImportSettled();
        await wrapper.vm.$nextTick();
        expect(highlightCodeBlock).toHaveBeenCalledTimes(1);
        // There is no streaming/final branch to toggle any more: the component has exactly one
        // highlight entry point, so successive token states all re-invoke the same composable.
        await wrapper.setProps({ token: { lang: "typescript", text: "const ab = 12" } });
        await vi.dynamicImportSettled();
        expect(highlightCodeBlock).toHaveBeenCalledTimes(2);
        await wrapper.setProps({ token: { lang: "text", text: "const abc = 123" } });
        await vi.dynamicImportSettled();
        expect(highlightCodeBlock).toHaveBeenCalledTimes(3);
    });

    it("Dual-theme CSS variables survive DOMPurify into the rendered pre", async () => {
        const { default: CodeBlockToken } = await import("../components/tokens/CodeBlockToken.vue");
        const wrapper = mount(CodeBlockToken, { props: tokenProps("const a = 1") });
        await vi.dynamicImportSettled();
        await wrapper.vm.$nextTick();
        const pre = wrapper.find("pre.shiki");
        expect(pre.exists()).toBe(true);
        expect(pre.attributes("style")).toContain("--shiki-light-bg");
        const span = wrapper.find("pre.shiki span");
        expect(span.attributes("style")).toContain("--shiki-dark");
    });

    it("falls back to escaped plain text when highlighting fails", async () => {
        const { default: CodeBlockToken } = await import("../components/tokens/CodeBlockToken.vue");
        const wrapper = mount(CodeBlockToken, { props: tokenProps("boom") });
        await vi.dynamicImportSettled();
        await wrapper.vm.$nextTick();
        const code = wrapper.find("code");
        expect(code.text()).toBe("boom");
        expect(wrapper.html()).not.toContain("<script");
    });

    it("a slow in-flight highlight never paints over a newer token state", async () => {
        const { default: CodeBlockToken } = await import("../components/tokens/CodeBlockToken.vue");
        let releaseFirst!: (value: string | null) => void;
        highlightCodeBlock.mockImplementationOnce(
            () =>
                new Promise<string | null>((resolve) => {
                    releaseFirst = resolve;
                }),
        );
        const wrapper = mount(CodeBlockToken, { props: tokenProps("slow version") });
        await wrapper.vm.$nextTick();
        // The second state resolves immediately and must win.
        highlightCodeBlock.mockImplementationOnce(
            async () => '<pre class="shiki"><code><span class="fast-mark">FAST</span></code></pre>',
        );
        await wrapper.setProps({ token: { lang: "typescript", text: "fast version" } });
        await vi.dynamicImportSettled();
        await wrapper.vm.$nextTick();
        expect(wrapper.text()).toContain("FAST");
        // Releasing the stale first response must not repaint the older state.
        releaseFirst(SHIKI_HTML);
        await vi.dynamicImportSettled();
        await wrapper.vm.$nextTick();
        expect(wrapper.text()).toContain("FAST");
        expect(wrapper.text()).not.toContain("slow version");
    });
});
