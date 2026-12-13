/**
 * Agent principal 夹具的会话创建与选择器步骤。
 *
 * <p>由 `agent-principal.ts` 拆分而来。
 */
import { expect, type APIRequestContext, type Locator, type Page } from "@playwright/test";
import { CP_URL } from "./journey";
import { seedUserAgentTemplate } from "./agent-template-fixture";
import { AGENT_NAME_PATTERN } from "./agent-name";
import { LONG_TIMEOUT_MS } from "../../timeouts";
import {
    chooseWorkspacePrincipalById,
    type AgentAuth,
    type ProviderConnectionRow,
    isUsableConnection,
    listUserConnections,
    type PrincipalOptions,
    type SessionOptions,
    DEFAULT_SYSTEM_PROMPT,
    instanceRoleIdsForCreate,
    seedPrincipalManagementGrant,
    isSessionCreateRequest,
} from "./agent-principal-setup";

export async function ensureUserDefaultFakeConnection(
    request: APIRequestContext,
    auth: AgentAuth,
): Promise<string> {
    const headers: Record<string, string> = {
        Authorization: `Bearer ${auth.accessToken}`,
        "Content-Type": "application/json",
    };
    if (auth.workspaceId) headers["X-Workspace-Id"] = auth.workspaceId;
    const rows = await listUserConnections(request, auth);
    // 已有任意 READY USER 连接时不再补 default。否则 spec 自建
    // `connectionKey=r6-…` 后本 helper 再补一条，会把用户变成 2 条候选，
    // createSession 被 CP 以 PROVIDER_CONNECTION_AMBIGUOUS 拒绝（报告 §2.1 G）。
    const ready = rows.filter(isUsableConnection);
    if (ready.length > 0) return ready[0]!.id;
    const found = rows.find(
        (row) => row.providerId === "openai" && row.connectionKey === "default",
    );
    if (found?.status === "READY" && found.enabled !== false) return found.id;
    let connection = found;
    if (!connection) {
        const fakeLlmPort = process.env.XIHE_FAKE_LLM_PORT;
        if (!fakeLlmPort) {
            throw new Error(
                "ensureUserDefaultFakeConnection needs XIHE_FAKE_LLM_PORT (the host runner provides it)",
            );
        }
        const created = await request.post(`${CP_URL}/api/v1/provider-connections`, {
            headers,
            data: {
                providerId: "openai",
                apiTypeId: "openai-chat-completions",
                apiTypeVersion: 1,
                apiKey: "sk-fake-openai-key",
                connectionKey: "default",
                label: "e2e default fake connection (USER)",
                scope: "USER",
                modelDiscovery: "manual",
                // 解析只看 providerId+connectionKey；mock 车道 profile.model 是 "mock"，
                // write_file 车道是 "fake-openai" —— 两个都登记，聊天选模型时才不会空。
                manualModels: ["mock", "fake-openai"],
                baseUrl: `http://127.0.0.1:${fakeLlmPort}/openai/v1`,
            },
        });
        expect(created.ok(), await created.text()).toBe(true);
        connection = (await created.json()) as ProviderConnectionRow;
    }
    const verified = await request.post(
        `${CP_URL}/api/v1/provider-connections/${connection.id}/verify`,
        { headers },
    );
    expect(verified.ok(), await verified.text()).toBe(true);
    return connection.id;
}

export async function provisionWorkspaceAgentPrincipal(
    request: APIRequestContext,
    auth: AgentAuth,
    {
        name,
        actions = ["read"],
        systemPrompt = DEFAULT_SYSTEM_PROMPT,
        defaultModelProvider,
        defaultModelName,
    }: PrincipalOptions,
): Promise<string> {
    const headers = {
        Authorization: `Bearer ${auth.accessToken}`,
        "Content-Type": "application/json",
        // D21: WORKSPACE-scope principal creation requires an explicit workspace context.
        "X-Workspace-Id": auth.workspaceId,
    };
    // Fail fast when the caller forgot `ensureWorkspace()`. Passing a null workspace
    // would seed a grant row with `resource = null`, and the real failure would surface much later
    // (workspace-scoped 404/403 deep inside the agent flow) instead of here.
    // CP 对不合法主体名回答 400 INVALID_NAME_FORMAT；夹具名先在本层 fail-fast，
    // 免得错误在 agent 流程深处才冒出来（新夹具名一律用 agentName() 生成）。
    if (!AGENT_NAME_PATTERN.test(name)) {
        throw new Error(
            `provisionWorkspaceAgentPrincipal: invalid agent principal name ${JSON.stringify(name)}`,
        );
    }
    if (!auth.workspaceId) {
        throw new Error(
            "provisionWorkspaceAgentPrincipal requires a workspace; call ensureWorkspace() first",
        );
    }
    // 建 principal 的用户必须自己有一条 key=default 的 USER 连接，否则后续建会话 409。
    await ensureUserDefaultFakeConnection(request, auth);
    const me = await request.get(`${CP_URL}/api/v1/auth/me`, { headers });
    expect(me.ok(), await me.text()).toBe(true);
    const { id: userId } = (await me.json()) as { id: string };
    seedPrincipalManagementGrant(userId, auth.workspaceId, actions);

    const toolPermissions = actions.map((actionClass) => ({ actionClass, resource: "*" }));
    const roleIds = actions.includes("exec")
        ? await instanceRoleIdsForCreate(request, headers, auth.workspaceId)
        : [];
    // The template is a row in `agent_templates`. The preset is seeded
    // directly because CP has no preset write face (see agent-template-fixture.ts).
    const { templateId } = await seedUserAgentTemplate(request, headers, {
        userId,
        name,
        description: "Isolated Agent principal fixture for host E2E",
        systemPrompt,
        toolMode: "workspace",
        modelIntent: { provider: "openai", model: "fake-openai" },
        presetPermissions: toolPermissions,
    });

    const created = await request.post(`${CP_URL}/api/v1/agent-principals`, {
        headers,
        data: {
            name,
            templateId,
            ...(roleIds.length > 0 ? { presetIds: roleIds } : {}),
            // create 的 body 白名单不收 `scope`（"body 去 scope，传旧值 400，无兼容分支"）；
            // 主体归属由**工作区上下文**（上面的 `X-Workspace-Id`）表达。
            // 这里既不送 `scope`，也不做"兼容旧值"分支——
            // 契约变了就在夹具侧同步，而不是放宽断言。
            // 只在调用方显式给了模型意图时才带上这两个键。
            ...(defaultModelProvider ? { defaultModelProvider } : {}),
            ...(defaultModelName ? { defaultModelName } : {}),
        },
    });
    expect(created.status(), await created.text()).toBe(201);
    const { principalId } = (await created.json()) as { principalId: string };

    const bound = await request.put(
        `${CP_URL}/api/v1/workspaces/${auth.workspaceId}/agents/${principalId}`,
        {
            headers,
            data: { permissions: toolPermissions },
        },
    );
    expect(bound.status(), await bound.text()).toBe(200);
    return principalId;
}

/**
 * 建会话。
 *
 * **0623 起**：多工作区账号上无工作区上下文的 `POST /api/v1/sessions` 会 409
 * `WORKSPACE_CONTEXT_REQUIRED`（产品刻意拒绝歧义，不猜"恰好第一个工作区"）。
 *
 * 传 `workspaceId` 时走**路径形式** `POST /api/v1/workspaces/{id}/sessions` 并同时带
 * `X-Workspace-Id`（路径与头一致，双保险；UI 的 `createSessionForWorkspace` 也用路径形式）。
 * 不传时保持旧行为，既有 0622 spec 不受影响。
 */
export async function createSessionWithPrincipal(
    request: APIRequestContext,
    auth: AgentAuth,
    {
        principalId,
        title,
        workspaceId,
        binding,
        providerConnectionId,
        modelProvider,
        modelName,
    }: SessionOptions & { workspaceId?: string },
): Promise<string> {
    // 调用方普遍已经把 workspaceId 放在 auth 上，但 options
    // 里漏传。默认取 auth.workspaceId，保证会话走 path 形式并归属 workspace，而不是
    // 落到 `/sessions` 的「独立会话」。
    const resolvedWorkspaceId = workspaceId ?? auth.workspaceId;
    const url = resolvedWorkspaceId
        ? `${CP_URL}/api/v1/workspaces/${resolvedWorkspaceId}/sessions`
        : `${CP_URL}/api/v1/sessions`;
    const headers: Record<string, string> = { Authorization: `Bearer ${auth.accessToken}` };
    if (resolvedWorkspaceId) headers["X-Workspace-Id"] = resolvedWorkspaceId;
    // 显式连接优先；未显式给时只在 0 条 READY 时补一条 default。
    // 恰好 1 条 READY 时**不**把它转成显式 providerConnectionId —— 显式连接会让 CP 跳过
    // 三件套默认解析，随后 bindApiTemplate 因 modelName 为空拒绝（`modelName is required`）。
    // 留空则 CP 走默认解析，单候选不会歧义；多条保持 CP 的显式 400。
    const resolvedProviderConnectionId = providerConnectionId;
    if (!resolvedProviderConnectionId) {
        const ready = (await listUserConnections(request, auth)).filter(isUsableConnection);
        if (ready.length === 0) {
            await ensureUserDefaultFakeConnection(request, auth);
        }
    }
    const response = await request.post(url, {
        headers,
        data: {
            title,
            agentPrincipalId: principalId,
            // 有绑定才带（不传 ⇒ 与旧行为逐字节一致）。
            ...(binding ?? {}),
            // 有显式模型身份才带（同上，缺席 = 隐式解析）。
            ...(resolvedProviderConnectionId
                ? { providerConnectionId: resolvedProviderConnectionId }
                : {}),
            ...(modelProvider ? { modelProvider } : {}),
            ...(modelName ? { modelName } : {}),
        },
    });
    expect(response.status(), await response.text()).toBe(201);
    const body = (await response.json()) as { id?: string; sessionId?: string },
        id = body.id ?? body.sessionId;
    expect(id, "session id must be returned").toBeTruthy();
    return id as string;
}

export async function isVisible(locator: Locator): Promise<boolean> {
    return locator.isVisible().catch(() => false);
}

/**
 * 失败时把"当前页面处于哪个分支"写进报错。之前 S2 只看到 `locator.click: Test timeout`
 * （等 `workspace-create-session` 180s），无法判断是"已有会话"还是"入口换了"。
 */
export async function describeSessionCreationState(page: Page): Promise<string> {
    const emptyStateButton = await page.getByTestId("workspace-create-session").count();
    const agentSelect = await page.getByTestId("workspace-agent-principal-select").count();
    return (
        `agent session creation did not reach the selector: url=${page.url()} ` +
        `emptyStateCreateButton=${emptyStateButton} agentSelect=${agentSelect}`
    );
}

/**
 * 真实用户入口是「新建对话」（`?newChat=1`）——`WorkspaceView` 看到该 query 就自己调用
 * `createSessionForWorkspace()` 打开 agent 选择器。
 *
 * 不能点 `workspace-create-session`：那是**空态**按钮（`WorkspaceView.vue` 的 `v-else` 分支），
 * 而 `sessionId` 只要 store 里有当前会话就为真（`WorkspaceView.vue` 的 computed），此时按钮根本
 * 不渲染 —— S2 曾因此干等 180s 超时。
 */
/**
 * 打开「选择 Agent」选择器（真实入口：新建对话 → `?newChat=1` → WorkspaceView 自己 pop）。
 * 幂等：选择器已经可见时什么都不做。
 */
export async function openAgentSessionSelector(page: Page): Promise<void> {
    const principalSelect = page.getByTestId("workspace-agent-principal-select");
    // `?newChat=1` 的 watcher 可能已经打开了选择器，此时不要再点入口（重复点击会重置已选值）。
    if (!(await isVisible(principalSelect))) {
        const desktopEntry = page.getByTestId("sidebar-new-chat");
        const mobileEntry = page.getByTestId("workspace-toolbar-new-chat-mobile");
        // The workspace overview (`/workbench/:id`) renders its own primary
        // CTA instead of the in-session empty-state button. Without this the helper waits for a
        // sidebar entry that is not on the overview page and the whole test times out.
        const overviewEntry = page.getByTestId("workspace-overview-open-sessions");
        // 首帧未渲染时单次 isVisible() 会直接判无入口。
        // 两个入口都 waitFor（同一 LONG_TIMEOUT_MS），谁先可见点谁。
        const firstVisible = await Promise.race([
            desktopEntry
                .waitFor({ state: "visible", timeout: LONG_TIMEOUT_MS })
                .then(() => "desktop")
                .catch(() => null),
            mobileEntry
                .waitFor({ state: "visible", timeout: LONG_TIMEOUT_MS })
                .then(() => "mobile")
                .catch(() => null),
            overviewEntry
                .waitFor({ state: "visible", timeout: LONG_TIMEOUT_MS })
                .then(() => "overview")
                .catch(() => null),
        ]);
        if (firstVisible === "overview") {
            await overviewEntry.click({ timeout: LONG_TIMEOUT_MS });
        } else if (firstVisible === "desktop") {
            await desktopEntry.click();
            // 搜索行 icon 是两项菜单（工作区新建 / 独立会话新建），
            // 触发器 testid 不变 ⇒ 这里点一次菜单项，语义仍是「在此工作区新建会话」。
            await page
                .getByTestId("sidebar-new-chat-workspace")
                .click({ timeout: LONG_TIMEOUT_MS });
        } else if (firstVisible === "mobile") {
            await mobileEntry.click({ timeout: LONG_TIMEOUT_MS });
        } else {
            throw new Error(
                `no new-chat entry point is visible: ${await describeSessionCreationState(page)}`,
            );
        }
    }
    await expect(principalSelect, await describeSessionCreationState(page)).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
}

export async function createWorkspaceSessionWithPrincipal(
    page: Page,
    principalId: string,
): Promise<string> {
    await openAgentSessionSelector(page);
    const principalSelect = page.getByTestId("workspace-agent-principal-select");
    // reka Select —— 按 id 反查名字后点选项（见 resolvePrincipalNameForPicker）。
    await chooseWorkspacePrincipalById(page, principalSelect, principalId);

    const responsePromise = page.waitForResponse((response) =>
        isSessionCreateRequest(response.url(), response.request().method()),
    );
    await page.getByTestId("workspace-create-agent-session").click();
    const response = await responsePromise;
    expect(response.status(), await response.text()).toBe(201);
    const body = (await response.json()) as { id?: string; sessionId?: string },
        sessionId = body.id ?? body.sessionId;
    expect(sessionId, "session id must be returned").toBeTruthy();
    await expect(page.getByTestId("chat-input")).toBeVisible();
    return sessionId as string;
}
