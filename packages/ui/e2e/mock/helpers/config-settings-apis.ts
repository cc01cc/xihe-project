/**
 * Config Settings 三层的 `mockConfigAPIs` 路由桩（原为 describe 作用域内的嵌套函数）。
 *
 * <p>由 `config-settings.spec.ts` 拆分而来。
 */
import { mockSelfPermissions, CONFIG_DOMAINS } from "./config-settings-fixtures";

export async function mockConfigAPIs(page: any, options: { delayMs?: number } = {}) {
    // Catch-all first: Playwright routes are LIFO, specific routes below win.
    await page.route("**/api/v1/**", async (route: any) => {
        if (options.delayMs) await new Promise((resolve) => setTimeout(resolve, options.delayMs));
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({}),
        });
    });
    // 上面的兜底把页面**合法调用**的会话列表也答成 `{}`，而
    // `api.ts:3107-3114 normalizeSessionListPayload` 要求 `sessions` 数组 ⇒ throw ⇒ logger[ERROR]
    // ⇒ `helpers/page-failures.ts:44` 的共享 console 门「no unexpected console errors」红。
    // 这不是产品缺陷，是**桩给了非法形状**：`WorkspaceSessionGroups` 首屏要读独立会话与
    // 工作区会话，两条都被兜底吞掉。修法照**同目录既有 spec** 的先例
    // ：注册在兜底**之后**（Playwright LIFO ⇒ 后注册优先），只给集合面
    // 一个合法信封，非 GET 仍 `route.fallback()` 交回上层桩。
    // **为什么不 passthrough 给 mock server**：本 spec 跑 index 链路，`helpers/chain.ts:79
    // mockApiEnvFor("index") = "0"` ⇒ `vite.config.ts:136/155` 不挂 mock 中间件 ⇒ `route.continue()`
    // 会落到 vite 的 SPA 回落（200 HTML），JSON 解析炸得更响。index 链路只能按契约给形状。
    // **读数机制**：含视觉基线的用例修前**不是「没走到 skip」**——
    // `e2e/helpers/visual.ts:28 test.skip(true)` 在非 linux 平台执行了，红来自**之后的 auto fixture teardown**
    // （`helpers/mock-test.ts:79 expectNoPageFailures`，`{auto:true}`）⇒ skip 已触发 + 门红 = failed；门绿 = skipped。
    // ⇒ **这套套件里 skipped 不是免检区**（teardown 门仍能把 skip 的用例判红），且这些用例在 Windows 上
    // **视觉断言零执行**（仪器覆盖边界，别读成「它在保护视觉回归」）。两种说法排查方向不同：前者查渲染/取数，
    // 后者查桩形状。
    // **边界（别照抄到别处）**：`{sessions: []}` 是**合法空集**，只因为本 spec 不断言会话内容。
    // 要验会话内容的 spec 必须给真行 —— 空集会让断言变成空断言。
    // **不放宽 console 门、不给 sessions 错误加白名单**（那是把判据改绿）。
    await page.route(/\/api\/v1\/sessions(?:\?.*)?$/, (route: any) => {
        if (route.request().method() !== "GET") return route.fallback();
        return route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ sessions: [] }),
        });
    });
    // The workspace settings page resolves the workspace context first.
    await page.route("**/api/v1/workspaces/11111111-1111-4111-8111-111111111111", (route: any) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                id: "11111111-1111-4111-8111-111111111111",
                name: "Mock Workspace",
            }),
        }),
    );
    await page.route("**/api/v1/config/**", async (route: any) => {
        const url = new URL(route.request().url()),
            domain = url.pathname.split("/").pop() ?? "";
        if (options.delayMs) await new Promise((resolve) => setTimeout(resolve, options.delayMs));
        if (route.request().method() === "PUT") {
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ status: "ok", keys: 1 }),
            });
            return;
        }
        const entries = CONFIG_DOMAINS[domain] ?? {};
        // Layer views get the includeMeta envelope; resolved reads stay flat.
        const body = url.searchParams.has("layer")
            ? {
                  domain,
                  entries,
                  envOverridden: domain === "embedding" ? { model: "env-embedding-model" } : {},
              }
            : entries;
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(body),
        });
    });
    await page.route("**/api/v1/config/*/meta**", async (route: any) => {
        const url = new URL(route.request().url()),
            domain = url.pathname.split("/")[4] ?? "",
            layer = url.searchParams.get("layer") ?? "instance",
            entries = CONFIG_DOMAINS[domain] ?? {};
        const keys = Object.keys(entries).map((key) => {
            const locked = domain === "embedding" && key === "model";
            return {
                key,
                source: locked ? "env" : layer,
                locked,
                writable: !locked,
                reason: locked ? "ENV_LOCKED" : null,
                instanceEligible: true,
                defaultPresent: false,
                overridable: true,
            };
        });
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ domain, layer, keys }),
        });
    });
    await page.route("**/api/v1/events**", (route: any) =>
        route.fulfill({
            status: 200,
            headers: { "Content-Type": "text/event-stream" },
            body: "retry: 5000\n\n",
        }),
    );
    // WorkspaceMcpPanel 是「实例注册表开关清单」，挂载即读
    // `mcp-effective` / `mcp-disabled`。兜底 `{}` 会让面板落 `loadError`，行与 switch 都不渲染。
    await page.route(
        "**/api/v1/workspaces/11111111-1111-4111-8111-111111111111/mcp-effective",
        (route: any) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    servers: [
                        {
                            name: "mock-mcp",
                            transport: "stdio",
                            label: "mock-mcp",
                            enabled: true,
                        },
                    ],
                    count: 1,
                }),
            }),
    );
    await page.route(
        "**/api/v1/workspaces/11111111-1111-4111-8111-111111111111/mcp-disabled",
        (route: any) =>
            route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ disabled: [] }),
            }),
    );
    // 必须在本函数的兜底**之后**注册（LIFO），否则空投影 ⇒ 实例层域页 403。
    await mockSelfPermissions(page);
}
