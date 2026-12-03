import { expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { EXPECT_TIMEOUT_MS } from "../timeouts";

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";

/**
 * task-185：chat 页面包屑曾经只有两段且没有当前项；task-1796 收口为
 * `工作台 › 工作区 › 会话` 后，chat 与普通工作区页一样有三段，
 * 末段是唯一 `BreadcrumbPage`。本 spec 读段结构与 `aria-current` 一起验证。
 */
test.describe("task-185 chat 页面包屑段结构", () => {
    test("chat 与 scheduled-tasks 的段数/末段标签/aria-current 一起报", async ({ page }) => {
        await setupMockAuth(page, {});
        await setupMockSessions(page, { sessions: [{ id: "task185-session", title: "T185" }] });
        const reads: Record<string, unknown> = {};

        for (const target of [
            {
                name: "chat",
                path: "/workbench/" + WORKSPACE_ID + "/session/task185-session",
            },
            { name: "scheduled", path: "/workbench/" + WORKSPACE_ID + "/scheduled-tasks" },
        ]) {
            await page.goto(target.path);
            const bar = page.locator('[data-testid="workspace-status-bar"]');
            await bar.waitFor({ state: "visible", timeout: EXPECT_TIMEOUT_MS });
            reads[target.name] = await page.evaluate(() => {
                const root = document.querySelector('[data-testid="workspace-breadcrumb"]');
                const barEl = document.querySelector('[data-testid="workspace-status-bar"]');
                const items = root
                    ? Array.from(root.querySelectorAll('[data-slot="breadcrumb-item"]'))
                    : [];
                const last = items.at(-1) ?? null;
                return {
                    breadcrumbRoots: document.querySelectorAll(
                        '[data-testid="workspace-breadcrumb"]',
                    ).length,
                    segments: items.map((item) => (item.textContent ?? "").trim()),
                    lastSegmentTag: last
                        ? (last.querySelector("a, span")?.tagName.toLowerCase() ?? null)
                        : null,
                    hasPageSegment: root
                        ? root.querySelectorAll('[data-slot="breadcrumb-page"]').length
                        : 0,
                    statusBarAriaCurrent: barEl
                        ? barEl.querySelectorAll("[aria-current]").length
                        : -1,
                };
            });
        }

        console.log("[task185] " + JSON.stringify(reads));

        type Seg = {
            breadcrumbRoots: number;
            segments: string[];
            lastSegmentTag: string | null;
            hasPageSegment: number;
            statusBarAriaCurrent: number;
        };
        const chat = reads.chat as Seg;
        const scheduled = reads.scheduled as Seg;

        // **前提先过**：状态栏与面包屑都渲染了 —— 否则读到的 0 可能是「没渲染」而不是「没当前项」。
        expect(chat.breadcrumbRoots, "前提：chat 页面包屑渲染").toBe(1);
        expect(scheduled.breadcrumbRoots, "前提：scheduled 页面包屑渲染").toBe(1);
        expect(
            chat.statusBarAriaCurrent,
            "前提：chat 页状态栏渲染（-1 = 状态栏不存在）",
        ).toBeGreaterThanOrEqual(0);
        expect(
            scheduled.statusBarAriaCurrent,
            "前提：scheduled 页状态栏渲染",
        ).toBeGreaterThanOrEqual(0);

        // task-1796 收口后的层级是「工作台 › 工作区 › 会话」：会话页也有第三段，
        // 且末段 BreadcrumbPage 是唯一当前项；旧 D-1548 的两段/零当前项口径已退役。
        expect(chat.segments.length, "会话页面包屑 3 段").toBe(3);
        expect(chat.hasPageSegment, "会话页有 breadcrumb-page 末段").toBe(1);
        expect(chat.statusBarAriaCurrent, "会话页只有一个 aria-current").toBe(1);
        expect(scheduled.segments.length, "D-1548：scheduled 3 段").toBe(3);
        expect(scheduled.hasPageSegment, "D-1548：scheduled 有 breadcrumb-page 末段").toBe(1);
        expect(scheduled.statusBarAriaCurrent, "D-1548：scheduled aria-current = 1").toBe(1);
    });
});
