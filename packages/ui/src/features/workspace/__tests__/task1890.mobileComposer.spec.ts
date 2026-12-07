import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";

/**
 * task-1890 / P1-R2-03 — 390×844 会话 composer 底部被裁.
 *
 * jsdom 没有布局引擎，`getBoundingClientRect` 恒为 0，量不出真实几何；这几条断言因此钉
 * **结构契约**（真实栈几何由 task-1751 verifier 在同一 HEAD 复验）：
 * ① composer 是常驻底栏，`shrink-0` —— 不得参与 flex 收缩，否则消息列很长时会被压到
 *    内容高度以下、工具栏溢出后被裁；
 * ② safe-area padding 必须带 `0px` 兜底 —— 变量未定义时 `calc()` 非法会让整条 padding 失效；
 * ③ 列高链是有界列：ChatPanel `h-full max-h-full min-h-0`、页面根 `h-full min-h-0 flex-col`；
 * ④ 输入框 `max-h-[240px]` 保留（不是靠缩小输入区换高度）。
 */

const read = (relative: string): string => readFileSync(new URL(relative, import.meta.url), "utf8");

describe("task-1890 mobile composer layout contract", () => {
    it("keeps the composer unshrinkable with a safe-area fallback", () => {
        const source = read("../chat/components/InputArea.vue");
        const templateStart = source.lastIndexOf("<template>");
        const marker = source.lastIndexOf('data-testid="chat-composer"');
        const composer = source.slice(Math.max(templateStart, marker - 600), marker + 100);
        expect(composer).toContain("shrink-0");
        expect(composer).toContain("calc(var(--mobile-safe-area-inset-bottom,0px)");
        expect(source).toContain("max-h-[240px]");
    });

    it("keeps ChatPanel a bounded column", () => {
        const source = read("../chat/components/ChatPanel.vue");
        const start = source.lastIndexOf("<template>");
        const root = source.slice(start, start + 900);
        expect(root).toContain("h-full");
        expect(root).toContain("max-h-full");
        expect(root).toContain("min-h-0");
        expect(root).toContain("flex-col");
    });

    it("gives the routed session page a bounded flex root", () => {
        const source = read("../pages/SessionWorkspaceView.vue");
        expect(source).toContain("h-full min-h-0");
        expect(source).toContain('data-testid="session-workspace-page"');
    });

    it("restores the safe-area var when the surface unmounts", () => {
        const source = read("../../../composables/useMobileSafeArea.ts");
        const teardown = source.slice(source.indexOf("onBeforeUnmount"));
        expect(teardown).toContain("removeProperty(BOTTOM_INSET_VAR)");
    });
});
