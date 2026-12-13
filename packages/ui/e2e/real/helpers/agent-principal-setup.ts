/**
 * Agent principal 夹具的身份/角色/连接准备与 principal 创建。
 *
 * <p>由 `agent-principal.ts` 拆分而来。
 */
import { expect, type APIRequestContext, type Locator, type Page } from "@playwright/test";
import { CP_URL } from "./journey";
import { seedUserGrantPermissions, standardWorkspaceUserPermissions } from "./user-grants";
import { chooseRekaOption } from "./reka-select";
import { LONG_TIMEOUT_MS } from "../../timeouts";
// timeout-exempt: long E2E step(s) run at LONG_TIMEOUT_MS (default 30 s)

export const escapeRegExp = (value: string): string =>
    value.replace(/[.*+?^${}()|[\]\\]/g, String.raw`\$&`);

/**
 * reka Select 的选项只以可见文本渲染（reka SelectItem 不出
 * data-value），按 principalId 选不了项。从页面 localStorage 取 token，经列表端点
 * 反查 principal 名，供 chooseRekaOption 按 "agent.name · templateName" 文本匹配。
 */
export async function resolvePrincipalNameForPicker(
    page: Page,
    principalId: string,
): Promise<string> {
    const token = await page.evaluate(() => localStorage.getItem("xihe-token") ?? "");
    expect(
        token,
        "resolvePrincipalNameForPicker needs xihe-token (installAuth first)",
    ).toBeTruthy();
    const res = await page.request.get(CP_URL + "/api/v1/agent-principals", {
        headers: { Authorization: "Bearer " + token },
    });
    expect(res.ok(), await res.text()).toBe(true);
    const body = (await res.json()) as {
        principals?: Array<{ id?: string; principalId?: string; name?: string }>;
    };
    const hit = (body.principals ?? []).find((p) => (p.id ?? p.principalId) === principalId);
    expect(hit?.name, "principal " + principalId + " must be listed for the caller").toBeTruthy();
    return hit!.name!;
}

/** 按 id 在 reka 工作区 agent 选择器里点选项（选项文本 = "agent.name · templateName"）。 */
export async function chooseWorkspacePrincipalById(
    page: Page,
    trigger: Locator,
    principalId: string,
): Promise<void> {
    const name = await resolvePrincipalNameForPicker(page, principalId);
    await chooseRekaOption(page, trigger, new RegExp(escapeRegExp(name)));
}
export type AgentAuth = { accessToken: string; workspaceId: string };
/** GET /api/v1/provider-connections 的 connections[] 元素里本夹具用到的字段。 */
export type ProviderConnectionRow = {
    id: string;
    providerId: string;
    connectionKey: string;
    status?: string;
    enabled?: boolean;
};

export function isUsableConnection(row: ProviderConnectionRow): boolean {
    return row.status === "READY" && row.enabled !== false;
}

export async function listUserConnections(
    request: APIRequestContext,
    auth: AgentAuth,
): Promise<ProviderConnectionRow[]> {
    const headers: Record<string, string> = {
        Authorization: `Bearer ${auth.accessToken}`,
        "Content-Type": "application/json",
    };
    if (auth.workspaceId) headers["X-Workspace-Id"] = auth.workspaceId;
    const list = await request.get(`${CP_URL}/api/v1/provider-connections`, { headers });
    expect(list.ok(), await list.text()).toBe(true);
    return ((await list.json()) as { connections?: ProviderConnectionRow[] }).connections ?? [];
}
export type ToolAction = "read" | "write" | "exec";
export type PrincipalOptions = {
    name: string;
    actions?: ToolAction[];
    systemPrompt?: string;
    /**
     * 模型意图。**可选** —— 不传时不带这两个键（既有调用点
     * 行为不变）。参与者视图的 `defaultModelProvider/Name` 直接取自 principal，所以需要
     * "AGENT 行有模型段"的场景必须显式给值；不给值时 UI 会（正确地）不渲染模型段。
     */
    defaultModelProvider?: string;
    defaultModelName?: string;
};
export type SessionOptions = {
    principalId: string;
    title: string;
    /**
     * 显式钉定建会话用的 provider 连接与模型身份（模型身份 =
     * connectionId + modelId，SessionService.bindApiTemplate:505 对显式连接强制
     * requireModel ⇒ modelName 必须同批给）。创建门把「多条 READY 候选」显式化为
     * 400 PROVIDER_CONNECTION_AMBIGUOUS 并提示 pass providerConnectionId explicitly；
     * 三个字段均可选透传，不传 = 隐式解析。
     */
    providerConnectionId?: string;
    modelProvider?: string;
    modelName?: string;
    /**
     * 显式绑定（可选）：POST /api/v1/sessions 的 binding 字段，满足
     * `ApiRequestTemplateService.admissionSnapshot` —— 不传则**裸会话**，agent dispatch 会
     * 409 `API_TYPE_REBIND_REQUIRED`。字段名即 wire 名（providerConnectionId/modelProvider/modelName/
     * contextTemplateLayer/Id/Version）。
     */
    binding?: {
        providerConnectionId: string;
        modelProvider: string;
        modelName: string;
        contextTemplateLayer: string;
        contextTemplateId: string;
        contextTemplateVersion: number;
    };
};

export const DEFAULT_SYSTEM_PROMPT = "Use only the Workspace tools provided by CP.";

/**
 * `exec` 不在 AGENT_USER（默认实例角色）与 WS_EDITOR（默认工作区
 * 角色）里，只剩显式的 WS_RUNNER 携带。principal 的有效权限 = 角色基线 ∩ workspace cap，所以
 * `exec@*` 的 cap 超过一个只绑了 AGENT_USER 的 principal，`setWorkspaceCap` 会 403
 * `AGENT_PERMISSION_SCOPE_EXCEEDED`（principal-exceeding=[exec@*]）。
 *
 * 唯一能在 cap 出现之前写绑定的入口是创建请求的 `roleIds`（实例绑定不做 cap 校验）；反过来先建
 * workspace 角色绑定会被「role atoms exceed the agent's workspace cap」409 拦住。默认实例角色不是
 * 自动叠加的：`roleIds` 非空时 `bindInstanceRoles` 只绑这个集合，所以必须把 AGENT_USER 一起带上。
 */
export const AGENT_USER_ROLE_NAME = "AGENT_USER";
export const WS_RUNNER_ROLE_NAME = "WS_RUNNER";

export async function instanceRoleIdsForCreate(
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
): Promise<string[]> {
    const res = await request.get(`${CP_URL}/api/v1/presets?workspaceId=${workspaceId}`, {
        headers,
    });
    expect(res.ok(), await res.text()).toBe(true);
    const roles = (await res.json()) as Array<{ id?: string; name?: string }>;
    return [AGENT_USER_ROLE_NAME, WS_RUNNER_ROLE_NAME].map((name) => {
        const role = roles.find((row) => row.name === name);
        expect(role?.id, `role ${name} must be listed for an agent-binding caller`).toBeTruthy();
        return role!.id!;
    });
}

export function seedPrincipalManagementGrant(
    userId: string,
    workspaceId: string,
    actions: ToolAction[],
): void {
    // One direct grant row per subject — merge into the existing row
    // (the journey user may already carry a spec-seeded direct grant).
    // WS_RUNNER 同时携带 USE_WORKSPACE_RUNTIME；实例绑定的 subset 守卫只认 caller 在
    // **instance** 作用域的持有量，而普通账号的该 atom 只在 workspace 作用域（WS_OWNER/WS_EDITOR）。
    seedUserGrantPermissions(userId, [
        ...standardWorkspaceUserPermissions(workspaceId),
        ...actions.map((actionClass) => ({ actionClass, resource: "*" })),
        ...(actions.includes("exec")
            ? [{ actionClass: "USE_WORKSPACE_RUNTIME", resource: "*" }]
            : []),
    ]);
}

/**
 * Session creation has TWO surfaces —
 * `POST /api/v1/sessions` (header-only form) and
 * `POST /api/v1/workspaces/{workspaceId}/sessions` (path form, what the UI sends).
 * Matching only the header-only path makes every `waitForResponse`/`waitForRequest`
 * around a UI-created session hang until timeout, so all e2e matchers go through
 * this single predicate instead of `url().endsWith("/api/v1/sessions")`.
 */
export function isSessionCreateRequest(url: string, method: string): boolean {
    if (method !== "POST") return false;
    return /^\/api\/v1\/(workspaces\/[^/]+\/)?sessions$/.test(new URL(url).pathname);
}

/**
 * 选择 composer 的 TO 收件人（`RecipientField`，testid `to-targets-*`）。
 *
 * 产品口径（`useRecipientTargets.toTargetsPayload`）：**默认不选 = 省略 to = CP 按普通消息
 * 只落库、不建 run**（`ChatMessageOnlyFlow`, `cause=no_target_selection`）。approval 类
 * 用例必须显式选中 Agent，否则 chat 202 的 body 没有 `runId`，审批卡也不会出现。
 */
export async function selectChatRecipient(page: Page, displayName: string): Promise<void> {
    const input = page.getByTestId("to-targets-input");
    await expect(input, "TO 收件人输入框必须可见（会话名册已加载）").toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
    await input.fill(displayName);
    await input.press("Enter");
    await expect(page.getByTestId("to-targets-chip")).toHaveCount(1, {
        timeout: LONG_TIMEOUT_MS,
    });
}
/**
 * 为「当前 token 的消费用户」补齐一条 USER 层的默认 fake 连接。
 *
 * 为什么需要（实测机制，不是猜）：mock 车道 runner 只写 **instance 层** profile
 * `{providerId: openai, connectionKey: default, model: mock}`（`scripts/e2e-host.mjs`
 * configureFakeLlm 分支），而 `ConfigService.strictResolveConnection` 对
 * `profileScope ∈ {user, instance}` 一律要求 **消费用户自己** 有一条
 * `OWNER_USER + userId + providerId + connectionKey` 且 READY 的连接
 * （`ConfigService.java:1204-1217`）。spec 里新注册的用户天然没有连接 ⇒ 建会话
 * 409 `LLM_PROFILE_CONFLICT`。
 *
 * 幂等：已有同 providerId+connectionKey 的 READY 连接时直接复用；否则 verify 到 READY。
 */
