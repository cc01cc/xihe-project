import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { ACTION_TIMEOUT_MS } from "../timeouts";

const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";

test.use({
    mockAllow: [...DEFAULT_MOCK_ALLOW, String.raw`/workspaces/[^/]+/sessions$`],
});

test("工作区地址的会话 GET 不是读面；读列表走 /sessions，写面仍可 POST", async ({ page }) => {
    await setupMockAuth(page);
    await setupMockSessions(page, { createSession: true });
    // Relative fetch needs a real page origin; an empty browser tab cannot resolve `/api/v1/*`.
    await page.goto("/");

    const readStatus = await page.evaluate(async (workspaceId) => {
        // fixture-only: mock lane 的 API 语义探针（读面必须走 /sessions），不从页内发请求就测不到这条契约
        const response = await fetch("/api/v1/sessions", {
            headers: { "X-Workspace-Id": workspaceId },
        });
        return response.status;
    }, WORKSPACE_ID);
    expect(readStatus, "GET /sessions + X-Workspace-Id 必须是真实读面").toBe(200);

    const falseRead = await page.evaluate(async (workspaceId) => {
        // fixture-only: 反向探针（工作区地址 GET 必须 405），被测对象就是 mock 路由本身
        const response = await fetch(`/api/v1/workspaces/${workspaceId}/sessions`);
        return { status: response.status, body: await response.json() };
    }, WORKSPACE_ID);
    expect(falseRead.status, "工作区地址 GET 不许返回假列表").toBe(405);
    expect((falseRead.body as { code?: string }).code).toBe("METHOD_NOT_ALLOWED");

    const created = await page.evaluate(async (workspaceId) => {
        // fixture-only: 写面探针（工作区地址 POST 仍可创建会话），验证读写两面没有被一起关掉
        const response = await fetch(`/api/v1/workspaces/${workspaceId}/sessions`, {
            method: "POST",
            headers: { "content-type": "application/json" },
            body: JSON.stringify({
                title: "task-1789",
                agentPrincipalId: "00000000-0000-4000-8000-0000000000a1",
            }),
        });
        return { status: response.status, body: await response.json() };
    }, WORKSPACE_ID);
    expect(created.status, "工作区地址 POST 必须仍可创建会话").toBe(201);
    expect((created.body as { workspaceId?: string }).workspaceId).toBe(WORKSPACE_ID);

    await expect(page.getByTestId("workspace-picker")).toHaveCount(0, {
        timeout: ACTION_TIMEOUT_MS,
    });
});
