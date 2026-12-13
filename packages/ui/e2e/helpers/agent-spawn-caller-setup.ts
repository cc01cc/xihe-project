/**
 * agent-spawn-caller：前置准备与父会话创建（阶段一）。
 *
 * <p>由 `agent-spawn-caller.spec.ts` 拆分而来（阶段函数 + 显式 ctx）。
 */
import type { APIRequestContext, Page } from "@playwright/test";
import { expect, test } from "@playwright/test";
import { writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import {
    chooseWorkspacePrincipalById,
    isSessionCreateRequest,
} from "../real/helpers/agent-principal";
import {
    CP_URL,
    ensureAgentWorkspaceBinding,
    registerJourneyUser,
    seedPage,
} from "../real/helpers/journey";
import { workspaceSessionPath } from "../../src/lib/routes";
import { LONG_TIMEOUT_MS } from "../timeouts";
import {
    FAKE_LLM_URL,
    UUID_PATTERN,
    assertSpawnGrantSurvivedCapPut,
    createSpawnCapabilityRole,
    ensureFakeChatConnection,
    queryIsolatedPostgres,
    requireUuid,
    seedUserSpawnPermissions,
} from "./agent-spawn-caller-fixtures";

export interface ConsoleErrorEvent {
    text: string;
    sourceUrl: string;
    lineNumber: number;
    observedAt: string;
}

export interface SessionRunsResponse {
    status: number;
    url: string;
    body?: unknown;
}

export interface BrowserHttpFailure {
    method: string;
    url: string;
    resourceType: string;
    status: number;
    problemCode: string | null;
    problemDetail: string | null;
    requestId: string | null;
    correlationHeaders: Record<string, string>;
    observedAt: string;
    metadataCaptureFailed?: boolean;
}

export interface BrowserChatSubmission {
    idempotencyKey: string | null;
    body: string;
}

export interface DerivedStateResponse {
    status: number;
    body: {
        sessionId?: string;
        activeChildren?: Array<{
            childSessionId: string;
            runId: string;
            name: string | null;
            status: string;
        }>;
        terminalNotices?: Array<{
            childSessionId: string;
            runId: string;
            name: string | null;
            state: string;
            terminalAt: string;
        }>;
    };
}

/** 阶段一的跨阶段状态（显式字段，禁止 any）。 */
export interface AgentSpawnCallerState {
    pageErrors: string[];
    consoleErrors: string[];
    apiFailures: string[];
    consoleErrorEvents: ConsoleErrorEvent[];
    sessionRunsResponses: SessionRunsResponse[];
    chatSessionRequests: string[];
    browserHttpFailures: BrowserHttpFailure[];
    browserChatRequests: string[];
    httpFailureCaptures: Promise<void>[];
    browserChatSubmissions: BrowserChatSubmission[];
    derivedStateResponses: DerivedStateResponse[];
    workspaceId: string;
    workspaceHeaders: Record<string, string>;
    principalId: string;
    parentSessionId: string;
    parentSessionInitialTitle: string;
}

export async function runAgentSpawnCallerSetup(
    page: Page,
    request: APIRequestContext,
): Promise<AgentSpawnCallerState> {
    const pageErrors: string[] = [],
        consoleErrors: string[] = [],
        apiFailures: string[] = [];
    const consoleErrorEvents: Array<{
        text: string;
        sourceUrl: string;
        lineNumber: number;
        observedAt: string;
    }> = [];
    const sessionRunsResponses: Array<{ status: number; url: string; body?: unknown }> = [];
    const chatSessionRequests: string[] = [];
    const browserHttpFailures: Array<{
        method: string;
        url: string;
        resourceType: string;
        status: number;
        problemCode: string | null;
        problemDetail: string | null;
        requestId: string | null;
        correlationHeaders: Record<string, string>;
        observedAt: string;
        metadataCaptureFailed?: boolean;
    }> = [];
    const httpFailureCaptures: Promise<void>[] = [],
        browserChatRequests: string[] = [];
    const browserChatSubmissions: Array<{ idempotencyKey: string | null; body: string }> = [];
    const derivedStateResponses: Array<{
        status: number;
        body: {
            sessionId?: string;
            activeChildren?: Array<{
                childSessionId: string;
                runId: string;
                name: string | null;
                status: string;
            }>;
            terminalNotices?: Array<{
                childSessionId: string;
                runId: string;
                name: string | null;
                state: string;
                terminalAt: string;
            }>;
        };
    }> = [];
    page.on("pageerror", (error) => pageErrors.push(error.message));
    page.on("console", (message) => {
        if (message.type() === "error") {
            consoleErrors.push(message.text());
            const location = message.location();
            consoleErrorEvents.push({
                text: message.text(),
                sourceUrl: location.url,
                lineNumber: location.lineNumber,
                observedAt: new Date().toISOString(),
            });
        }
    });
    page.on("requestfailed", (failed) => {
        if (failed.url().startsWith(CP_URL)) apiFailures.push(`${failed.method()} ${failed.url()}`);
    });
    page.on("response", (response) => {
        if (response.status() < 400) return;
        const browserRequest = response.request(),
            safeUrl = new URL(response.url()),
            url = `${safeUrl.origin}${safeUrl.pathname}`;
        const capture = response
            .allHeaders()
            .then(async (responseHeaders) => {
                const requestHeaders = browserRequest.headers();
                let problemCode: string | null = null,
                    problemDetail: string | null = null;
                try {
                    const payload = JSON.parse(await response.text()) as {
                        code?: unknown;
                        detail?: unknown;
                    };
                    if (typeof payload.code === "string") problemCode = payload.code;
                    if (typeof payload.detail === "string") problemDetail = payload.detail;
                } catch {
                    // Non-JSON error body (e.g. a proxy HTML page) keeps both fields null.
                }
                browserHttpFailures.push({
                    method: browserRequest.method(),
                    url,
                    resourceType: browserRequest.resourceType(),
                    status: response.status(),
                    problemCode,
                    problemDetail,
                    requestId: responseHeaders["x-request-id"] ?? null,
                    correlationHeaders: Object.fromEntries(
                        [
                            "x-request-id",
                            "x-chat-run-id",
                            "x-operation-id",
                            "x-agent-session-id",
                            "x-workspace-id",
                            "x-session-id",
                        ]
                            .filter((name) => requestHeaders[name])
                            .map((name) => [name, requestHeaders[name]]),
                    ),
                    observedAt: new Date().toISOString(),
                });
            })
            .catch(() => {
                browserHttpFailures.push({
                    method: browserRequest.method(),
                    url,
                    resourceType: browserRequest.resourceType(),
                    status: response.status(),
                    problemCode: null,
                    problemDetail: null,
                    requestId: null,
                    correlationHeaders: {},
                    observedAt: new Date().toISOString(),
                    metadataCaptureFailed: true,
                });
            });
        httpFailureCaptures.push(capture);
    });
    page.on("request", (outgoing) => {
        if (outgoing.url().includes("/api/v1/chat/sessions")) {
            chatSessionRequests.push(outgoing.url());
        }
        if (outgoing.url().includes("/api/v1/chat")) {
            browserChatRequests.push(outgoing.method());
            if (outgoing.method() === "POST") {
                browserChatSubmissions.push({
                    idempotencyKey: outgoing.headers()["idempotency-key"] ?? null,
                    body: outgoing.postData() ?? "",
                });
            }
        }
    });
    page.on("response", async (response) => {
        if (
            !response.url().includes("/api/v1/sessions/") ||
            !response.url().endsWith("/derived-state")
        )
            return;
        try {
            derivedStateResponses.push({ status: response.status(), body: await response.json() });
        } catch {
            derivedStateResponses.push({ status: response.status(), body: {} });
        }
    });
    page.on("response", async (response) => {
        if (response.request().method() !== "GET") return;
        const pathname = new URL(response.url()).pathname;
        if (!pathname.startsWith("/api/v1/chat/sessions/") || !pathname.endsWith("/runs")) return;
        let body: unknown = null;
        try {
            body = await response.json();
        } catch {
            body = null;
        }
        sessionRunsResponses.push({ status: response.status(), url: response.url(), body });
    });

    const fakeHealth = await request.get(`${FAKE_LLM_URL}/health`);
    expect(fakeHealth.ok(), "spawn fake LLM must be ready").toBeTruthy();
    expect(((await fakeHealth.json()) as { mode: string }).mode).toBe("spawn_agent");

    const owner = await registerJourneyUser(request, "agent-spawn-host");
    const ownerMe = await request.get(`${CP_URL}/api/v1/auth/me`, { headers: owner.headers });
    expect(ownerMe.ok(), await ownerMe.text()).toBeTruthy();
    const userId = requireUuid(((await ownerMe.json()) as { id: string }).id);
    const workspaceId = requireUuid(owner.workspaceId);
    const workspaceHeaders = { ...owner.headers, "X-Workspace-Id": workspaceId };
    seedUserSpawnPermissions(userId, workspaceId);
    // 会话创建要解析到"本用户的"READY chat 连接（instance 层 profile → 消费方 USER 连接）。
    await ensureFakeChatConnection(request, workspaceHeaders);

    // 能力走 instance 面角色绑定（创建时 roleIds）→ 再设 workspace cap。
    // 不再需要「空 cap 建绑定行 → workspace 绑角色」的三段顺序：那是「role=reach」下
    // 唯一会被 cap 门拒绝的走法（409 ROLE_BINDING_EXCEEDS_CAP，spawn11 实证）。
    const spawnRoleId = createSpawnCapabilityRole();
    const principalResponse = await request.post(`${CP_URL}/api/v1/agent-principals`, {
        headers: workspaceHeaders,
        data: { name: "CPMCPSpawnE2E", presetIds: [spawnRoleId] },
    });
    expect(principalResponse.status(), await principalResponse.text()).toBe(201);
    const principalId = requireUuid(
        ((await principalResponse.json()) as { principalId: string }).principalId,
    );

    const bindingResponse = await request.put(
        `${CP_URL}/api/v1/workspaces/${workspaceId}/agents/${principalId}`,
        {
            headers: workspaceHeaders,
            data: { permissions: [{ actionClass: "SPAWN_AGENT", resource: "*" }] },
        },
    );
    expect(bindingResponse.status(), await bindingResponse.text()).toBe(200);
    assertSpawnGrantSurvivedCapPut(principalId, spawnRoleId);
    await ensureAgentWorkspaceBinding(workspaceId);

    seedPage(page, owner);
    const workspaceFileToolRequestPromise = page.waitForRequest(
        (outgoing) => {
            if (outgoing.method() !== "POST" || !outgoing.url().includes("/api/v1/mcp"))
                return false;
            try {
                const payload = outgoing.postDataJSON() as {
                    method?: string;
                    params?: { name?: string; arguments?: { path?: string } };
                };
                return payload.method === "tools/call" && payload.params?.name === "list_directory";
            } catch {
                return false;
            }
        },
        { timeout: LONG_TIMEOUT_MS },
    );
    await page.goto(`/workbench/${workspaceId}`, { waitUntil: "load" });
    const workspaceFileToolRequest = await workspaceFileToolRequestPromise,
        workspaceFileToolResponse = await workspaceFileToolRequest.response();
    expect(
        workspaceFileToolResponse,
        "workspace UI list_directory must receive a response",
    ).not.toBeNull();
    expect(workspaceFileToolResponse!.status()).toBe(200);
    const workspaceFileRequestHeaders = await workspaceFileToolRequest.allHeaders(),
        workspaceFileResponseHeaders = await workspaceFileToolResponse!.allHeaders();
    expect(workspaceFileRequestHeaders.authorization).toBe(owner.headers.Authorization);
    expect(workspaceFileRequestHeaders["x-chat-run-id"]).toBeUndefined();
    expect(workspaceFileRequestHeaders["x-operation-id"]).toBeUndefined();
    expect(workspaceFileResponseHeaders["x-request-id"]).toBeTruthy();
    expect(await workspaceFileToolResponse!.json()).toHaveProperty("result");
    await expect(page.getByTestId("workspace-tree-loading")).toBeHidden({
        timeout: LONG_TIMEOUT_MS,
    });
    await expect
        .poll(
            async () =>
                (await page
                    .getByTestId("workspace-empty-state")
                    .isVisible()
                    .catch(() => false)) || (await page.getByRole("treeitem").count()) > 0,
            { timeout: LONG_TIMEOUT_MS },
        )
        .toBeTruthy();
    const emptyStateVisible = await page.getByTestId("workspace-empty-state").isVisible();
    const visibleTreeItemCount = await page.getByRole("treeitem").count();
    const visibleTreeState = emptyStateVisible
        ? "empty"
        : visibleTreeItemCount > 0
          ? "tree"
          : "unknown";
    expect(visibleTreeState).not.toBe("unknown");
    const workspaceFileRequestBody = workspaceFileToolRequest.postDataJSON() as {
        method: string;
        params: { name: string; arguments: { path?: string } };
    };
    const userRequestId = workspaceFileResponseHeaders["x-request-id"];
    expect(userRequestId).toMatch(UUID_PATTERN);
    const evidence = {
        method: workspaceFileRequestBody.method,
        tool: workspaceFileRequestBody.params.name,
        path: workspaceFileRequestBody.params.arguments.path ?? "",
        userBearerMatched:
            workspaceFileRequestHeaders.authorization === owner.headers.Authorization,
        hasAgentRunContext: Boolean(workspaceFileRequestHeaders["x-chat-run-id"]),
        hasAgentOperationContext: Boolean(workspaceFileRequestHeaders["x-operation-id"]),
        responseStatus: workspaceFileToolResponse!.status(),
        requestId: userRequestId,
        visibleTreeState,
        visibleTreeItemCount,
    };
    const evidenceJson = JSON.stringify(evidence, null, 2);
    const runId = (process.env.XIHE_E2E_RUN_ID ?? "manual").replace(/[^a-zA-Z0-9-]/g, "-");
    const evidencePath = resolve(
        process.cwd(),
        "../../.local/dev",
        `host-auth-${runId}-workspace-tree`,
    );
    const screenshot = await page.screenshot();
    await writeFile(`${evidencePath}.json`, evidenceJson);
    await writeFile(`${evidencePath}.png`, screenshot);
    process.stdout.write(
        `[PLAN-0420] host-auth-evidence=${evidencePath}.json; screenshot=${evidencePath}.png\n`,
    );
    await test.info().attach("workspace-ui-file-tool-auth.json", {
        body: evidenceJson,
        contentType: "application/json",
    });
    await test.info().attach("workspace-file-tree.png", {
        body: screenshot,
        contentType: "image/png",
    });
    const createSession = page.getByTestId("workspace-create-session");
    await expect(createSession).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await createSession.click();
    const principalPicker = page.getByTestId("workspace-agent-principal-select");
    await expect(principalPicker).toBeVisible();
    // reka Select —— 按 id 反查名字后点选项。
    await chooseWorkspacePrincipalById(page, principalPicker, principalId);
    const sessionResponsePromise = page.waitForResponse((response) =>
        isSessionCreateRequest(response.url(), response.request().method()),
    );
    await page.getByTestId("workspace-create-agent-session").click();
    const sessionResponse = await sessionResponsePromise;
    expect(sessionResponse.status(), await sessionResponse.text()).toBe(201);
    const createdParent = (await sessionResponse.json()) as { id: string; title?: string };
    const parentSessionId = requireUuid(createdParent.id);
    const parentSessionInitialTitle =
        createdParent.title ??
        queryIsolatedPostgres(`SELECT title FROM sessions WHERE id = '${parentSessionId}'::uuid`);
    await expect(page).toHaveURL(workspaceSessionPath(workspaceId, parentSessionId));
    await expect(page.getByTestId("chat-input")).toBeVisible();
    await expect
        .poll(
            () =>
                derivedStateResponses.some(
                    (item) => item.status === 200 && item.body.sessionId === parentSessionId,
                ),
            { timeout: LONG_TIMEOUT_MS },
        )
        .toBeTruthy();

    queryIsolatedPostgres(
        `UPDATE sessions SET approval_mode = 'manual' WHERE id = '${parentSessionId}'::uuid`,
    );
    const sessionView = await request.get(`${CP_URL}/api/v1/sessions/${parentSessionId}`, {
        headers: workspaceHeaders,
    });
    expect(sessionView.ok(), await sessionView.text()).toBeTruthy();
    expect(((await sessionView.json()) as { agentPrincipalId: string }).agentPrincipalId).toBe(
        principalId,
    );

    return {
        pageErrors,
        consoleErrors,
        apiFailures,
        consoleErrorEvents,
        sessionRunsResponses,
        chatSessionRequests,
        browserHttpFailures,
        browserChatRequests,
        httpFailureCaptures,
        browserChatSubmissions,
        derivedStateResponses,
        workspaceId,
        workspaceHeaders,
        principalId,
        parentSessionId,
        parentSessionInitialTitle,
    };
}
