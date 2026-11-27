/**
 * task-1298：markstream-vue 2.0.11 → 2.0.28 的渲染面判据。
 *
 * <p>为什么需要这一份：既有 spec（`chatBubbleTypography.spec.ts`）只读上游 CSS token，
 * 没有任何一条覆盖 `src/main.ts:46` 的 KaTeX **worker** 路径。升 minor 时最容易断的正是这条：
 * 导出子路径改名（`workers/katexRenderer.worker`）会让动态 import 抛错并被 `catch` 静默吞掉，
 * 公式退化成纯文本而没有任何测试变红。</p>
 *
 * <p>**判据性质（别读大）**：第一条是**行为**判据（真实渲染出 `.katex` 节点，用块级
 * `$$...$$`：行内 `$...$` 在 `mode="chat"` 下被上游有意关掉，实测见证据
 * `katex-worker-proof.txt`）。第二/三条是**形态 + 解析**判据 —— 证明 main.ts 注册的是
 * 真 Worker 实例、catch 里没有「回落成同步渲染」的二次注册，且该导出子路径在 2.0.28 里真实存在。
 * jsdom 没有 `Worker` 全局，所以**这里不声称**「worker 线程里跑过一遍」。</p>
 */
import { readFileSync } from "node:fs";
import { resolve } from "node:path";

import { mount } from "@vue/test-utils";
import { afterEach, describe, expect, it } from "vitest";
import { disableKatex, enableKatex } from "markstream-vue";

const UI_ROOT = process.cwd();
const MAIN_SOURCE = readFileSync(resolve(UI_ROOT, "src/main.ts"), "utf8");

afterEach(() => {
    disableKatex();
});

describe("markstream 公式渲染面（2.0.28）", () => {
    it("enableKatex 后块级公式渲染出真实 KaTeX 节点，而不是原样文本", async () => {
        /* enableKatex 必须在渲染器模块初始化之前：markdown-it 的 math 开关是建实例时固定的。 */
        enableKatex(() => import("katex"));
        const { default: TextPart } = await import("../components/parts/TextPart.vue");

        const wrapper = mount(TextPart, {
            props: { content: "$$\nE=mc^2\n$$", isStreaming: false },
            attachTo: document.body,
        });
        /* enableKatex 是懒加载：首次渲染才 import('katex')，所以轮询等它落地。 */
        for (let i = 0; i < 60 && wrapper.findAll(".katex").length === 0; i += 1) {
            await new Promise((r) => setTimeout(r, 50));
            await wrapper.vm.$nextTick();
        }

        const html = wrapper.html();
        expect(wrapper.findAll(".katex").length, "块级公式必须产出 .katex 节点").toBeGreaterThan(0);
        expect(html, "渲染成功后不应再残留原始 $$...$$ 源码").not.toContain("$$");

        wrapper.unmount();
    });
});

describe("main.ts 的 KaTeX worker 接线（形态 + 解析）", () => {
    it("注册的是真 Worker 实例，不是同步渲染回落", () => {
        expect(MAIN_SOURCE, "必须调用 setKaTeXWorker").toContain("setKaTeXWorker(");
        expect(
            MAIN_SOURCE,
            "setKaTeXWorker 的实参必须是 new KaTeXWorker.default()（worker 实例）",
        ).toMatch(/setKaTeXWorker\(\s*new\s+KaTeXWorker\.default\(\)\s*\)/);
        expect(
            MAIN_SOURCE,
            "不得把 null/undefined 传给 setKaTeXWorker（那是关闭 worker）",
        ).not.toMatch(/setKaTeXWorker\(\s*(null|undefined)\s*\)/);
    });

    it("catch 分支没有二次注册（不得吞掉异常后偷偷改成主线程注册）", () => {
        const catchBlock =
            /catch\s*(?:\([^)]*\))?\s*\{([\s\S]*?)\}\s*\n\s*\}\s*\n\s*initKaTeXWorker\(\)/.exec(
                MAIN_SOURCE,
            );
        expect(
            catchBlock,
            "initKaTeXWorker 必须有 try/catch 形态（否则解析失败会炸首屏）",
        ).not.toBeNull();
        expect(catchBlock?.[1] ?? "", "catch 里不得再调用 setKaTeXWorker").not.toContain(
            "setKaTeXWorker",
        );
    });

    it("2.0.28 的 exports 仍提供 workers/katexRenderer.worker 子路径（改名即红）", () => {
        const pkg = JSON.parse(
            readFileSync(resolve(UI_ROOT, "node_modules/markstream-vue/package.json"), "utf8"),
        ) as { exports: Record<string, unknown>; version: string };
        expect(pkg.version, "本条必须跑在 2.0.28 上").toBe("2.0.28");
        expect(
            Object.keys(pkg.exports),
            "main.ts:46 依赖的动态 import 子路径在 2.0.28 必须仍存在",
        ).toContain("./workers/katexRenderer.worker");
        expect(MAIN_SOURCE, "main.ts 的动态 import 规格必须与 exports 子路径一致").toContain(
            '"markstream-vue/workers/katexRenderer.worker?worker"',
        );
    });
});
