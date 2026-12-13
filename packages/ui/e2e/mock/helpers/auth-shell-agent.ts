/**
 * 页面壳桩②：MCP 有效面/budget 快照、agent principal（含治理、记忆、技能、preset 绑定）。 注册位置保持在兜底路由之后（LIFO 语义见 auth.ts 头注释）。
 *
 * <p>由 `helpers/auth.ts` 拆分而来；入口与注册顺序的说明见 auth.ts 头注释。
 */
import { CHECKPOINT_RETENTION_FIXTURE, contextSourcesResponse } from "./stub-families";
import { type Page } from "@playwright/test";
import { MOCK_WORKSPACE_ID } from "./auth-fixtures";

export async function installShellAgentStubs(page: Page): Promise<void> {
    // 个人主体 / 实例主体：都是 `{ principals: [] }`（同 preview api-server.ts:800-803）。
    // 空集是真实的「mock 车道没有主体行」，不是不知道；写面不在本夹具范围内 ⇒ 非 GET 走 fallback。
    for (const principalsPath of ["agent-principals", "instance/agent-principals"]) {
        await page.route(`**/api/v1/${principalsPath}`, async (route) => {
            if (route.request().method() !== "GET") return route.fallback();
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ principals: [] }),
            });
        });
    }
    /**
     * The Session config shell reads the workspace's MCP
     * effective list on mount, and the merged members table reads one principal plus its
     * governance summary when a row expands. These are valid empty/single-row projections,
     * not "unknown route" fallbacks: return the CP's real wire shapes so the page-failure
     * gate distinguishes a missing fixture from a product failure.
     */
    await page.route(/\/api\/v1\/workspaces\/[^/]+\/mcp-effective(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ servers: [], count: 0 }),
        });
    });
    await page.route(/\/api\/v1\/instance\/mcp\/budget-caps\/snapshot(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const url = new URL(route.request().url());
        const scopeKind = url.searchParams.get("scopeKind") ?? "workspace";
        const scopeId = url.searchParams.get("scopeId") ?? "";
        const serverName = url.searchParams.get("serverName") ?? "mock-mcp";
        const windowStart = "2026-01-01T00:00:00Z";
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                serverName,
                period: "day",
                windowStart,
                depthLimit: 3,
                runFanoutLimit: 4,
                layers: [
                    {
                        kind: scopeKind,
                        scopeId,
                        serverName,
                        calls: {
                            used: 0,
                            configured: null,
                            effective: null,
                            remaining: null,
                            sourceLayer: scopeKind,
                        },
                        bytes: {
                            used: 0,
                            configured: null,
                            effective: null,
                            remaining: null,
                            sourceLayer: scopeKind,
                        },
                        softPct: null,
                        softThresholdTriggered: false,
                        period: "day",
                        windowStart,
                    },
                ],
            }),
        });
    });
    await page.route(/\/api\/v1\/agent-principals\/[^/]+\/governance(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const url = new URL(route.request().url());
        const principalId = url.pathname.split("/")[4] ?? "agent-1";
        const workspaceId = url.searchParams.get("workspaceId") ?? MOCK_WORKSPACE_ID;
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                principalId,
                name: "Mock Agent",
                ownerUserId: "user-1",
                disabled: false,
                disabledAt: null,
                origin: "USER",
                defaultModelProvider: null,
                defaultModelName: null,
                acceptsDelegation: true,
                binding: { workspaceId, bound: true, capSource: "workspace" },
                participationCounts: { all: 0, primary: 0, member: 0, guard: 0 },
                sessions: [],
                delegatedSessionCounts: { all: 0, direct: 0 },
                runs: [],
                decisions: [],
            }),
        });
    });
    await page.route(/\/api\/v1\/agent-principals\/[^/]+(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const principalId = new URL(route.request().url()).pathname.split("/")[4] ?? "agent-1";
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                principalId,
                name: "Mock Agent",
                templateId: null,
                templateName: null,
                createdAt: "2026-11-01T09:00:00Z",
                origin: "USER",
                defaultModelProvider: null,
                defaultModelName: null,
                allowedModels: [],
                disabledAt: null,
                hooks: null,
                contextPolicy: null,
                systemPrompt: null,
                acceptsDelegation: true,
                dataPartition: "principal",
                contentVisibilityPolicy: "owner_metadata_only",
            }),
        });
    });
    /**
     * The expanded agent row reads subject-scoped memories from the principal
     * route. One canonical read-only row is the mock lane's non-empty fixture; a spec that
     * needs empty/archived variants registers its own later route.
     */
    await page.route(/\/api\/v1\/agent-principals\/[^/]+\/memories(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                memories: [
                    {
                        id: "memory-1",
                        type: "profile",
                        pinned: true,
                        updatedAt: "2026-11-02T10:00:00Z",
                        content: "偏好中文回答",
                    },
                ],
            }),
        });
    });
    // The merged members table lazily expands each agent row and reads its principal-level
    // skills / preset bindings. Both are valid empty sets on this lane; without stubs the
    // expansion turns every members-page spec into a 404.
    await page.route(/\/api\/v1\/agent-principals\/[^/]+\/skills(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ items: [] }),
        });
    });
    await page.route(/\/api\/v1\/agent-principals\/[^/]+\/presets(?:\?.*)?$/, async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ bindings: [] }),
        });
    });

    // 上下文来源：单对象、只元数据（api.ts:3391-3399）。11 个不同 sessionId 共用这一条。
    await page.route("**/api/v1/context/*/sources", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        const url = new URL(route.request().url());
        const sessionId = url.pathname.split("/")[4] ?? "";
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(contextSourcesResponse(sessionId)),
        });
    });

    await page.route("**/api/v1/workspaces/*/checkpoints/retention", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify(CHECKPOINT_RETENTION_FIXTURE),
        });
    });

    // 技能定义列表：`{ items: [] }`（api.ts:3991 读 `items`）。实例层「没有技能定义」是合法空集。
    await page.route("**/api/v1/skills", async (route) => {
        if (route.request().method() !== "GET") return route.fallback();
        await route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ items: [] }),
        });
    });
}
