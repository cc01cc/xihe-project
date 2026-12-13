/**
 * 聊天写面（`POST /api/v1/chat`、`/models`）与全量兜底路由（`/api/v1/**`）。兜底必须先于显式桩注册（LIFO），所以单独成册，由 `setupMockAuth` 在固定位置调用。
 *
 * <p>由 `helpers/auth.ts` 拆分而来；入口与注册顺序的说明见 auth.ts 头注释。
 */
import { fulfillWorkspaceDetail } from "./workspace-fixture";
import { type mockRunsFor } from "./run-registry";
import { type mockApprovalsFor } from "./approval-registry";
import { type Page, test } from "@playwright/test";
import { randomUUID } from "node:crypto";
import { type MockAuthOptions } from "./auth-types";
import {
    type MockBranch,
    MOCK_ROOT_BRANCH_ID,
    MOCK_BOUND_PRINCIPAL_ID,
    sessionMonitorResponse,
} from "./auth-fixtures";

export interface ChatRouteContext {
    options: MockAuthOptions;
    workspaceEvents: "stream" | "off";
    branchesBySession: Map<string, MockBranch[]>;
    branchResponses: Map<
        string,
        {
            requestHash: string;
            response: { branchId: string; parentBranchId: string; forkPointMessageId: string };
        }
    >;
    runs: ReturnType<typeof mockRunsFor>;
    approvals: ReturnType<typeof mockApprovalsFor>;
}

/**`XH_FIXTURE_MONITOR=sse` 同样只喊一次。 */
let warnedLegacyMonitor = false;

export async function installChatFallbackRoutes(page: Page, ctx: ChatRouteContext): Promise<void> {
    const { options, workspaceEvents, branchesBySession, branchResponses, runs } = ctx;
    await page.route("**/api/v1/chat", async (route) => {
        const body = route.request().postDataJSON() as {
            branchId?: string;
            sessionId?: string;
        } | null;
        if (!body?.branchId) {
            await route.fulfill({
                status: 400,
                contentType: "application/problem+json",
                body: JSON.stringify({ code: "INVALID_REQUEST", detail: "branchId is required" }),
            });
            return;
        }
        // `POST /api/v1/chat` answers `202` with the full `ChatRunResponse`
        // (`origin`/`status`/`sessionId`/`runId` are required by the OpenAPI schema). The old
        // `{status:"accepted"}` body carried no `runId`, so the composer never recorded the run:
        // the assistant bubble could not be correlated with the SSE stream, and an `error` event
        // had nothing to attach to — the `message-error` banner never appeared.
        const runId = randomUUID();
        const sessionId = body.sessionId ?? "mock-session";
        runs.record({ runId, sessionId });
        await route.fulfill({
            status: 202,
            contentType: "application/json",
            body: JSON.stringify({
                origin: "user_submission",
                status: "accepted",
                sessionId,
                runId,
                messageId: randomUUID(),
            }),
        });
    });

    await page.route("**/api/v1/models", async (route) => {
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ models: {} }),
        });
    });

    // 未桩端点的 warn **按 (method, path) 去重** —— 同一端点会被轮询几百次，
    // 逐次打会把真正的红点淹掉；但「哪个 spec 发起」必须每处都点名（见下面 warn 里的 spec 字段）。
    const warnedUnstubbed = new Set<string>();
    await page.route("**/api/v1/**", async (route) => {
        const url = route.request().url();
        if (url.includes("/api/v1/workspaces/") && url.includes("/events")) {
            if (workspaceEvents === "off") {
                // 该 spec 明确要自己在网络层处理这条 URL（自有 429 桩 / 观察 request 事件）。
                // 退回一次性有限体口径 —— 代价是这个 spec 内仍有重连 churn。
                await route.fulfill({
                    status: 200,
                    headers: { "Content-Type": "text/event-stream" },
                    body: "retry: 1000\n\n",
                });
                return;
            }
            // 正常情况下**到不了这里** —— `installWorkspaceEventStream`（setupMockAuth 开头挂的
            // in-page fetch 覆盖）已经把这条 URL 截住并返回永不关闭的流。
            // 这里刻意返回 501 而不是任何有限体：finite body 会立刻结束响应，把
            // 101 次/30 s 重连风暴原样复活；而**静默**返回一个"看起来能用"的东西，会让
            // 又一次夹具回归无人发现。狼狈一点，可查一点。
            await route.fulfill({
                status: 501,
                contentType: "application/problem+json",
                body: JSON.stringify({
                    code: "FIXTURE_UNREACHABLE",
                    detail: "workspace event stream must be served by installWorkspaceEventStream (in-page fetch)",
                }),
            });
            return;
        }
        // `GET /chat/sessions/{id}/monitor` 是 **JSON** 聚合读（`openapi.yaml:2152-2156`，
        // `SessionMonitorResponse`），不是 SSE。旧桩按 `text/event-stream` 服务它，产品的
        // `api.getSessionMonitor` 按 JSON 读 ⇒ `session monitor fetch failed: Unexpected token
        // 'r', "retry: 1000 "`。契约站产品这边，所以修的是桩。
        // 保留 stub 的理由：不桩就逃到 dev proxy，真 CP 回 401，产品会把
        // mock 会话登出。
        if (url.includes("/api/v1/chat/sessions/") && url.includes("/monitor")) {
            if (process.env.XH_FIXTURE_MONITOR === "sse") {
                // 测量用对照：把 monitor 退回一次性 `text/event-stream` 口径，
                // 用来量 `session monitor fetch failed` 的 before 值。产品代码不读这个变量。
                if (!warnedLegacyMonitor) {
                    warnedLegacyMonitor = true;
                    console.warn(
                        "[fixture] XH_FIXTURE_MONITOR=sse ⇒ monitor 端点退回 SSE 桩（仅 before/after 对照测量用）",
                    );
                }
                await route.fulfill({
                    status: 200,
                    headers: { "Content-Type": "text/event-stream" },
                    body: "retry: 1000\n\n",
                });
                return;
            }
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify(sessionMonitorResponse()),
            });
            return;
        }
        // Only the endpoints that have their own route above may fall through; matching on
        // "contains /chat" also swallowed every `/api/v1/chat/runs/{id}/…` sub-resource
        // (guidance, recovery, cancel) and let it escape to the dev proxy, which answers
        // ECONNREFUSED — the run then looked broken for reasons that had nothing to do with
        // the code under test.
        const pathname = new URL(url).pathname;
        if (
            pathname === "/api/v1/events" ||
            pathname === "/api/v1/chat" ||
            pathname === "/api/v1/models"
        ) {
            return route.fallback();
        }
        const branchRoute = url.match(/\/api\/v1\/sessions\/([^/?]+)\/branches(?:\?|$)/);
        if (branchRoute) {
            const sessionId = branchRoute[1],
                method = route.request().method();
            if (method === "GET") {
                const items = branchesBySession.get(sessionId) ?? [
                    {
                        branchId: MOCK_ROOT_BRANCH_ID,
                        parentBranchId: null,
                        forkPointMessageId: null,
                        forkPointRunId: null,
                        createdAt: "2026-09-29T00:00:00.000Z",
                    },
                ];
                branchesBySession.set(sessionId, items);
                await route.fulfill({
                    status: 200,
                    contentType: "application/json",
                    body: JSON.stringify({ sessionId, items }),
                });
                return;
            }
            if (method === "POST") {
                const body = route.request().postDataJSON() as {
                    sourceBranchId?: string;
                    anchorMessageId?: string;
                };
                if (
                    !body.sourceBranchId ||
                    !body.anchorMessageId ||
                    !route.request().headers()["idempotency-key"]
                ) {
                    await route.fulfill({
                        status: 400,
                        contentType: "application/problem+json",
                        body: JSON.stringify({
                            code: "INVALID_REQUEST",
                            detail: "branch request is incomplete",
                        }),
                    });
                    return;
                }
                const key = `${sessionId}:${route.request().headers()["idempotency-key"]}`;
                const requestHash = `${body.sourceBranchId}:${body.anchorMessageId}`,
                    prior = branchResponses.get(key);
                if (prior && prior.requestHash !== requestHash) {
                    await route.fulfill({
                        status: 409,
                        contentType: "application/problem+json",
                        body: JSON.stringify({
                            code: "IDEMPOTENCY_KEY_CONFLICT",
                            detail: "branch key conflict",
                        }),
                    });
                    return;
                }
                const response = prior?.response ?? {
                    branchId: randomUUID(),
                    parentBranchId: body.sourceBranchId,
                    forkPointMessageId: body.anchorMessageId,
                };
                branchResponses.set(key, { requestHash, response });
                const items = branchesBySession.get(sessionId) ?? [
                    {
                        branchId: MOCK_ROOT_BRANCH_ID,
                        parentBranchId: null,
                        forkPointMessageId: null,
                        forkPointRunId: null,
                        createdAt: "2026-09-29T00:00:00.000Z",
                    },
                ];
                if (!items.some((item) => item.branchId === response.branchId)) {
                    items.push({
                        branchId: response.branchId,
                        parentBranchId: response.parentBranchId,
                        forkPointMessageId: response.forkPointMessageId,
                        forkPointRunId: null,
                        createdAt: new Date().toISOString(),
                    });
                }
                branchesBySession.set(sessionId, items);
                await route.fulfill({
                    status: 201,
                    contentType: "application/json",
                    body: JSON.stringify(response),
                });
                return;
            }
        }
        const workspaceMatch = url.match(/\/api\/v1\/workspaces\/([^/?]+)$/);
        if (workspaceMatch?.[1] === "current" && route.request().method() === "GET") {
            await route.fulfill({
                status: 404,
                contentType: "application/problem+json",
                body: JSON.stringify({
                    code: "WORKSPACE_NOT_FOUND",
                    detail: "No active workspace",
                }),
            });
            return;
        }
        if (
            workspaceMatch &&
            workspaceMatch[1] !== "current" &&
            route.request().method() === "GET"
        ) {
            // 工作区详情由**单一来源** `helpers/workspace-fixture.ts` 供给，
            // 不再在本文件里自编 `{ id, name, status }`。该响应带 14 个 wire 字段 + roots 投影，
            // 所以 `normalizeWorkspaceRoots` 这条映射**真正被执行到**（否则恒 undefined）。
            // 不用 `route.fallback()`：mock 车道 `XIHE_UI_MOCK_API=0`，插件中间件没挂，
            // 放行只会掉到真 CP（实测 401）。这条 lane 的数据面归 `helpers/workspace-fixture.ts`。
            await fulfillWorkspaceDetail(route, workspaceMatch[1], {
                workspace: options.workspace ?? {},
            });
            return;
        }
        const sessionMatch = url.match(/\/api\/v1\/sessions\/([^/?]+)/);
        if (sessionMatch && route.request().method() === "GET") {
            if (url.includes("/messages")) {
                await route.fulfill({
                    status: 200,
                    contentType: "application/json",
                    body: JSON.stringify([]),
                });
                return;
            }
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    id: sessionMatch[1],
                    title: "Mock Session",
                    workspaceId: "11111111-1111-4111-8111-111111111111",
                    createdAt: new Date().toISOString(),
                    updatedAt: new Date().toISOString(),
                    archived: false,
                    // Same reason as `setupMockSessions`: a real Session is created bound to an
                    // Agent principal, and a null one routes the composer into the binding
                    // dialog instead of sending.
                    agentPrincipalId: MOCK_BOUND_PRINCIPAL_ID,
                }),
            });
            return;
        }
        // **只给这两种形态，不补 `/workspaces/{id}/sessions`**。
        // 依据是实测而不是偏好 —— mock 录制 trace 聚合（r17 + workspace-members，12 passed /
        // 0 failed / flaky 0）：`GET /api/v1/sessions` 18 次（带 `X-Workspace-Id` 选工作区，
        // `composables/api.ts:3254-3261`）、`GET /api/v1/sessions?scope=workspaceless` 6 次
        // （`:3270-3276`）、`GET /api/v1/workspaces/{id}/sessions` **0 次**。该路径在 CP 只有 POST
        // （`docs/api/openapi.yaml:1194-1195`；`api.ts:3248-3250` 原文即「只有 POST」）⇒ 该前提
        // 在产品上不成立，补工作区形态是空转防御。
        // 顺带记住为什么本地桩看起来"是必需的"：本 handler 之后的 `**/api/v1/**` blanket 桩（LIFO
        // 后注册者胜）会盖掉这里，所以 spec 里那 13 处两形态桩是对 POST 路径形态的防御性外推（真受害面
        // 5 处），不是缺口的证据；要退役它们只能**主动删除**，不能靠"这里已经有了"。
        if (url.match(/\/api\/v1\/sessions(?:\?.*)?$/) && route.request().method() === "GET") {
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ sessions: [] }),
            });
            return;
        }
        if (url.includes("/api/v1/policy/mode") && route.request().method() === "GET") {
            const sessionId = new URL(url).searchParams.get("sessionId") ?? "mock-session";
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ sessionId, mode: "manual", sessionRules: 0 }),
            });
            return;
        }
        // **没桩 = 一次显式失败**（不是 `200 {}`）。
        // 任何落到这里的 `/api/v1/*`（**任意 method**，含 POST/PUT/DELETE）都回 404，不给 `200 + {}`：
        // `200 + {}` 把「没有夹具」伪装成「数据恰好为空」，而「空」在列表页里是
        // **合法状态** ⇒ 红点落在离根因很远的 DOM 断言上（`GET /api/v1/org-units`
        // 拿到 `{}` ⇒ 组织树空 ⇒ `waitForSelector` 等 30 s 超时），把人引去改产品代码。
        // 本文件里已有三处「为它打补丁」的既成证据（`workspaces/*/agents`、`/version`、run 列表
        // 与委派预算投影的默认桩）—— 一个逼人反复写补丁桩的兜底，本身就说明它选错了失败层。
        const path_ = new URL(url).pathname;
        const method_ = route.request().method();
        const unstubbedKey = `${method_} ${path_}`;
        if (!warnedUnstubbed.has(unstubbedKey)) {
            warnedUnstubbed.add(unstubbedKey);
            // spec 文件名：必须能直接指到「哪条用例发起的这条请求」，
            // 否则这条 warn 只是又一条噪声。`test.info()` 在用例上下文
            // 内可用，在 worker 级钩子里会抛 ⇒ 兜住。
            let specFile = "<unknown-spec>";
            try {
                specFile = test.info().file.replace(/\\/g, "/");
            } catch {
                // 非用例上下文（page 级夹具）：保留占位，不吞掉这条 warn。
            }
            console.warn(
                `[mock-fixture] 未桩端点（不是"空数据"，是**没有夹具**）：${unstubbedKey} · spec=${specFile} · ` +
                    "补显式桩（page.route 后注册优先；壳的固定请求见 task-144 那一批）—— 本夹具没有逃生阀（task-144）",
            );
        }
        await route.fulfill({
            status: 404,
            contentType: "application/problem+json",
            body: JSON.stringify({
                code: "NO_MOCK_FOR_ROUTE",
                method: method_,
                path: path_,
                detail:
                    "no mock route claimed this /api/v1 URL (task-64). Add an explicit page.route stub " +
                    "(page-level stubs registered after setupMockAuth win by LIFO). There is no permissive escape hatch (task-144).",
            }),
        });
    });

    // ─────────────────────────────────────────────────────────────────────────────
}
