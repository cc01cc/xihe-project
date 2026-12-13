import { describe, expect, it } from "vitest";

import type { ContainerId } from "../containers";
import type { ContainerRow } from "../containerTabNav";
import { focusableRows, resolveMoveKey, resolveNavKey, rowEntryTabId } from "../containerTabNav";

/**
 * 容器行键盘导航的**逻辑面**判据（jsdom 可跑，不需要浏览器）。
 * 效果面（真的挪了 `document.activeElement`）由浏览器层的键盘用例取证。
 */

function row(container: ContainerId, ids: string[], activeId: string | null = null): ContainerRow {
    return { container, tabs: ids.map((id) => ({ id })), activeId };
}

describe("rowEntryTabId（落点 = 激活页签，无则首个）", () => {
    it("有激活页签 ⇒ 落点就是它，不是第一个", () => {
        const value = row("main", ["session:s1", "environment"], "environment");
        expect(rowEntryTabId(value)).toBe("environment");
    });

    it("没有激活页签 ⇒ 首个", () => {
        expect(rowEntryTabId(row("main", ["session:s1", "environment"]))).toBe("session:s1");
    });

    it("激活页签不在本行里（脏状态）⇒ 退回首个，不返回不存在的 id", () => {
        expect(rowEntryTabId(row("main", ["session:s1"], "session:gone"))).toBe("session:s1");
    });

    it("空行 ⇒ null（空容器不渲染页签行，不该有入口）", () => {
        expect(rowEntryTabId(row("main", []))).toBeNull();
    });
});

describe("focusableRows / resolveNavKey（顺序取渲染出来的行 + 单行不吞键）", () => {
    it("**空容器不渲染页签行 ⇒ 顺序里没有它**（照 DOM 走会跳到不相邻的容器）", () => {
        const rows = [
            row("main", []),
            row("main", ["session:s1"], "session:s1"),
            row("right", ["code"], "code"),
        ];
        // 过滤面：三行里只有两行真的渲染了页签，且保持渲染顺序。
        expect(focusableRows(rows).map((item) => item.container)).toEqual(["main", "right"]);
        // 行为面：在 main 按 F6 ⇒ 到 right（**不是**空着的 tree）。
        expect(resolveNavKey("F6", { rows, current: "main", shift: false })).toEqual({
            kind: "focus",
            container: "right",
            tabId: "code",
            preventDefault: true,
        });
        // 从 right 再按 ⇒ 循环回 main（跳过的树不会把环打断）。
        expect(resolveNavKey("F6", { rows, current: "right", shift: false })).toMatchObject({
            kind: "focus",
            container: "main",
        });
    });

    it("两行齐全时正向循环 + 反向（Shift+F6）循环，落点用各自行的激活页签", () => {
        // 树不再是容器行（它是右栏的一个页签），可遍历行只剩中栏与右栏。
        const rows = [
            row("main", ["session:s1", "environment"], "environment"),
            row("right", ["monitor", "members"], "members"),
        ];
        expect(resolveNavKey("F6", { rows, current: "main", shift: false })).toMatchObject({
            container: "right",
            tabId: "members",
        });
        expect(resolveNavKey("F6", { rows, current: "right", shift: false })).toMatchObject({
            container: "main",
            tabId: "environment",
        });
        expect(resolveNavKey("F6", { rows, current: "right", shift: true })).toMatchObject({
            container: "main",
        });
        expect(resolveNavKey("F6", { rows, current: "main", shift: true })).toMatchObject({
            container: "right",
        });
    });

    it("**只有一行 ⇒ no-op 且 `preventDefault: false`**（吞掉就等于夺走浏览器级 F6）", () => {
        const rows = [row("right", []), row("main", ["session:s1"], "session:s1")];
        expect(resolveNavKey("F6", { rows, current: "main", shift: false })).toEqual({
            kind: "none",
            reason: "single-row",
            preventDefault: false,
        });
        expect(resolveNavKey("F6", { rows, current: "main", shift: true })).toMatchObject({
            reason: "single-row",
            preventDefault: false,
        });
    });

    it("焦点不在任何行里（null）⇒ 正向进第一行、反向进最后一行", () => {
        const rows = [
            row("main", ["session:s1"], "session:s1"),
            row("right", ["monitor"], "monitor"),
        ];
        expect(resolveNavKey("F6", { rows, current: null, shift: false })).toMatchObject({
            container: "main",
        });
        expect(resolveNavKey("F6", { rows, current: null, shift: true })).toMatchObject({
            container: "right",
        });
    });

    it("非 F6 键不认领（`preventDefault: false`，别的键归别人）", () => {
        const rows = [row("main", ["session:s1"], "session:s1")];
        expect(resolveNavKey("ArrowRight", { rows, current: "main", shift: false })).toEqual({
            kind: "none",
            reason: "not-navigation-key",
            preventDefault: false,
        });
    });
});

describe("resolveMoveKey（不静默 no-op，理由必须可读）", () => {
    it("单栏（只有一个页签行）⇒ 理由 = 没有相邻组", () => {
        const rows = [row("main", ["session:s1"], "session:s1")];
        expect(resolveMoveKey("right", { rows, current: "main" })).toEqual({
            kind: "blocked",
            reason: "no-neighbor",
            preventDefault: false,
        });
    });

    it("多行**也** blocked：默认路径的容器归属是 `containerOf` 纯函数 ⇒ 跨组移动不可表达", () => {
        const rows = [
            row("main", ["session:s1"], "session:s1"),
            row("right", ["monitor"], "monitor"),
        ];
        for (const direction of ["left", "right", "split"] as const) {
            expect(resolveMoveKey(direction, { rows, current: "main" })).toEqual({
                kind: "blocked",
                reason: "layout-model-cannot-move",
                preventDefault: false,
            });
        }
    });
});
