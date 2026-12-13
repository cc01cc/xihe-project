/**
 * run 读面与后台流：已登记 run 的 GET/cancel、user-events SSE、审批待决摘要、MCP 工具网关。 注册位置保持在兜底路由之后（LIFO 语义见 auth.ts 头注释）。
 *
 * <p>由 `helpers/auth.ts` 拆分而来；入口与注册顺序的说明见 auth.ts 头注释。
 */
import {
    type mockRunsFor,
    CHAT_RUN_NOT_FOUND,
    chatRunCancelProjection,
    chatRunProjection,
    parseChatRunPath,
} from "./run-registry";
import { mockApprovalsFor } from "./approval-registry";
import { type Page } from "@playwright/test";

export interface StreamContext {
    runs: ReturnType<typeof mockRunsFor>;
    approvals: ReturnType<typeof mockApprovalsFor>;
}

export async function installStreamStubs(page: Page, ctx: StreamContext): Promise<void> {
    const { runs, approvals } = ctx;
    // run 读面**必须注册在兜底 `**/api/v1/**` 之后**：
    // LIFO 下注册在兜底之前会被兜底盖住，run 表一次都不会生效
    // （实测：`GET /chat/runs/{id}` 与 `POST …/cancel` 全部落到「未桩端点」warn）。
    // run 读面：只服务**登记过**的 run。
    await page.route("**/api/v1/chat/runs/*", async (route) => {
        const request = route.request();
        if (request.method() !== "GET") return route.fallback();
        const parsed = parseChatRunPath(new URL(request.url()).pathname);
        if (!parsed || parsed.action !== "get") return route.fallback();
        const record = runs.get(parsed.runId);
        if (!record) {
            await route.fulfill({
                status: 404,
                contentType: "application/problem+json",
                body: JSON.stringify(CHAT_RUN_NOT_FOUND),
            });
            return;
        }
        // 审批事件是页面内推的，网络层看不到；重连那一帧会被 epoch 校验丢掉，
        // 客户端只能靠 run 读面（`pendingApprovals`，见 openapi `getChatRunStatus`）补读。
        // 这里按同一张 approval registry 派生待决信封，保证「补读」与「推送」是同一份事实。
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(
                chatRunProjection({
                    ...record,
                    pendingApprovals: mockApprovalsFor(page).envelopesForRun(record.runId),
                }),
            ),
        });
    });

    // 取消：未登记 ⇒ 404；已登记 ⇒ 状态推到 cancelled（响应 `{status, runId}`）。
    await page.route("**/api/v1/chat/runs/*/cancel", async (route) => {
        if (route.request().method() !== "POST") return route.fallback();
        const parsed = parseChatRunPath(new URL(route.request().url()).pathname);
        if (!parsed || parsed.action !== "cancel") return route.fallback();
        const record = runs.cancel(parsed.runId);
        if (!record) {
            await route.fulfill({
                status: 404,
                contentType: "application/problem+json",
                body: JSON.stringify(CHAT_RUN_NOT_FOUND),
            });
            return;
        }
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(chatRunCancelProjection(record)),
        });
    });

    // ③ 后台流与小面：
    //    - `user-events` 是 **SSE**（`src/features/workspace/chat/useUserChannelSSE.ts` 订阅它），
    //      不能回 JSON：镜像 preview api-server.ts:1085 的最小流（首帧 `connected` + `retry`，
    //      否则客户端会立刻重连、把日志刷满）。
    //    - `telemetry/logs` 是 POST（api-server.ts:1109 回 `{status:"ok"}`；产品不读返回）。
    //    - `approvals/pending` 是**裸数组**（api-server.ts:523），**内容不能恒空** ——
    // 它由 helpers/approval-registry.ts 的派生表给出（见下方 handler 注释）。
    //    - `provider-connections` 是 `{ connections: [] }`（既有 spec 同形：provider-protocol-groups）。
    await page.route("**/api/v1/user-events", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            headers: { "Content-Type": "text/event-stream", "Cache-Control": "no-cache" },
            body: "retry: 5000\n\nevent: connected\ndata: {}\n\n",
        });
    });

    await page.route("**/api/v1/telemetry/logs", async (route) => {
        if (route.request().method() !== "POST") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ status: "ok" }),
        });
    });

    // approvals/pending **不得恒空**。裸 `[]` 不是"空数据"，是一句断言：
    // "CP 认为没有任何待决审批"。客户端拿它对账（src/stores/agent.ts:306-323
    // reconcilePendingApprovals）⇒ SSE 刚推进来的卡会被撤掉，后续点击撞
    // `element is not detached from the DOM`（trace 证据）。
    // 派生表在 helpers/approval-registry.ts：生产者在 pushMockApproval()（推 SSE 的那一刻登记），
    // 消费者就是这条 handler —— 不另起第二份清单。
    await page.route("**/api/v1/approvals/pending", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(approvals.summaries()),
        });
    });

    // ⑥ `user-questions`：待处理提问的轮询面（`?state=pending`）。
    //    URL 带 `?state=pending` ⇒ glob **必须带尾部 `*`**（Playwright 的 `*` 不吃 `/`，但吃 query）。
    //    形状来自 preview api-server.ts:527：`{ items: [], pendingCount: 0 }`（**包装对象**，不是裸数组）。
    // 这条轮询只在配置域有值后才启动（页面壳依赖它），所以最容易被漏桩。
    await page.route("**/api/v1/user-questions*", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ items: [], pendingCount: 0 }),
        });
    });
    await page.route("**/api/v1/provider-connections", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ connections: [] }),
        });
    });

    // ④ 按 run / 按工作区读面：
    //    - `chat/runs/{id}/guidance` → `{ items, latestSequence }`（api.ts normalizeGuidanceSnapshot）。
    //    - `workspaces/{id}/checkpoints` → **裸数组**（preview api-server.ts:768 注释：api 要求裸数组）。
    //    - `workspaces/{id}/imports` → **裸数组**（api.ts listWorkspaceImports 只认数组）。
    //    - `workspaces/{id}/nested-repos` → `{ items }`（api.ts listWorkspaceNestedRepos 读 view.items）。
    await page.route("**/api/v1/chat/runs/*/guidance", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ items: [], latestSequence: 0 }),
        });
    });

    await page.route("**/api/v1/workspaces/*/checkpoints", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify([]),
        });
    });

    await page.route("**/api/v1/workspaces/*/imports", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify([]),
        });
    });

    await page.route("**/api/v1/workspaces/*/nested-repos", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ items: [] }),
        });
    });

    // ⑤ MCP 工具网关 `POST /api/v1/mcp`（JSON-RPC，api.ts callRuntimeTool）。外壳照 preview
    //    api-server.ts:542：非 2.0/非 tools-call 回 JSON-RPC error，tools/call 回 `result.isError`
    //    （= preview 的 UNKNOWN_TOOL 语义）。**不假装工具可用**：静默成功会让「工具其实没实现」
    //    在 UI 上表现成一切正常。唯一例外是 `list_directory`：默认工作区现在显式声明了根，
    //    文件树必然探测一次；空目录是真实的成功结果，不是「工具可用」的假证据。
    await page.route("**/api/v1/mcp", async (route) => {
        if (route.request().method() !== "POST") return route.fallback();
        let envelope: {
            id?: unknown;
            jsonrpc?: unknown;
            method?: unknown;
            params?: { name?: unknown };
        } = {};
        try {
            envelope = JSON.parse(route.request().postData() ?? "{}") as typeof envelope;
        } catch {
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    jsonrpc: "2.0",
                    id: null,
                    error: { code: -32700, message: "Parse error" },
                }),
            });
            return;
        }
        const id = envelope.id ?? null;
        if (envelope.jsonrpc !== "2.0" || typeof envelope.method !== "string") {
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    jsonrpc: "2.0",
                    id,
                    error: { code: -32600, message: "Invalid Request" },
                }),
            });
            return;
        }
        if (envelope.method !== "tools/call") {
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    jsonrpc: "2.0",
                    id,
                    error: {
                        code: -32601,
                        message: "Method not supported by mock: " + envelope.method,
                    },
                }),
            });
            return;
        }
        if (envelope.params?.name === "list_directory") {
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    jsonrpc: "2.0",
                    id,
                    result: {
                        content: [{ type: "text", text: JSON.stringify({ entries: [] }) }],
                    },
                }),
            });
            return;
        }
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                jsonrpc: "2.0",
                id,
                result: {
                    isError: true,
                    content: [
                        {
                            type: "text",
                            text: "mock 车道没有 MCP 工具夹具（task-144）：不要把它当契约证据",
                        },
                    ],
                },
            }),
        });
    });
}
