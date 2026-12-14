/**
 * chrome-lane 私有夹具补丁（本车道 spec 专用，不进共享夹具）。
 *
 * <p>**为什么必须放在 `setupMockSessions` 之后**：Playwright 的 `page.route` 是 LIFO（后注册优先），
 * 而共享夹具里有两处注册顺序/通配范围的问题会把合法读面打成 404，`page-failures` 三通道门再把
 * 正文断言全过的用例判红（实测红点不带任何断言语义，只有 404 计数）：</p>
 *
 * 1. `auth-sessions.ts` 里 sessions 的通用兜底桩注册在 `installSessionGrantAndAuditStubs` 之后
 *    ⇒ 吃掉 `GET /sessions/{id}/grant`，按「sessionId = grant」走 404。会话设置面板一挂载就读它。
 * 2. `auth-shell-agent.ts` 里的 skills 桩没有尾随通配，而 Playwright glob 是整 URL 匹配（含 query）
 *    ⇒ 带 `?definitionScope=…` 的 skills 读恒 404。技能定义列表一打开设置面板就读。
 *
 * <p>这两处在共享 helper 里各是**一行**修复（`route.fallback()` / 加尾随通配），已由 Lead 落地；
 * 本文件只是防御性兜底，让本车道 spec 按真实契约取到空集合，不伪造内容。</p>
 */
import type { Page } from "@playwright/test";
import { fulfilJson } from "./route-stubs";

/** 技能定义列表：`{ items: [] }` 是「实例/工作区没有技能定义」的合法空集（`api.ts:3991` 读 `items`）。 */
export async function installChromeSkillsStub(page: Page): Promise<void> {
    await page.route(/\/api\/v1\/skills(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await fulfilJson(route, { items: [] });
    });
}
