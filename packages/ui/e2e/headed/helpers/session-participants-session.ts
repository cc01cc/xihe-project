/**
 * session participants 夹具的绑定挑选、API 凭证缓存与工作区/principal 播种步骤。
 *
 * <p>由 `session-participants.spec.ts` 拆分而来。
 */
import { randomUUID } from "node:crypto";
import { expect, type APIRequestContext, type Page } from "@playwright/test";
import { provisionWorkspaceAgentPrincipal } from "../../real/helpers/agent-principal";
import { createDirectAttachWorkspace } from "../../real/helpers/workspace";
import { CP_URL } from "../../real/helpers/journey";
import {
    parseTemplateCatalog,
    pickChatConnection,
    pickModelName,
    publishedTemplates,
    // @ts-expect-error -- xihe-cli/*.mjs 未提供类型声明（存量 TS7016，拆分后集中在本模块）
} from "../../../../xihe-cli/session-binding.mjs";
import { agentName } from "../../real/helpers/agent-name";
import { GOLDPATH_EMAIL, GOLDPATH_PASSWORD } from "./session-participants-setup";
import { spState } from "./session-participants-state";
/**
 * 显式绑定：API 裸建会话（`POST /workspaces/{id}/sessions` 只带 agentPrincipalId）
 * 的 providerConnectionId/contextTemplate* 全为 null ⇒ agent dispatch 直接 409
 * `API_TYPE_REBIND_REQUIRED`（`ApiRequestTemplateService.admissionSnapshot` 刻意 fail-closed）。
 *
 * 这里复用 CLI 的**纯挑选函数**（不猜 id）：READY 的 chat 连接 + 已发布且与连接 apiType 兼容的
 * 模板（user→workspace→instance 顺序）+ 连接暴露的 chat 模型。与 `xihe verify` 同一套口径。
 */
export async function resolveHeadedSessionBinding(
    request: {
        get: (
            url: string,
            options?: { headers: Record<string, string> },
        ) => Promise<{
            status: () => number;
            json: () => Promise<unknown>;
            text: () => Promise<string>;
        }>;
    },
    token: string,
): Promise<{
    providerConnectionId: string;
    modelProvider: string;
    modelName: string;
    contextTemplateLayer: string;
    contextTemplateId: string;
    contextTemplateVersion: number;
}> {
    const headers = { Authorization: `Bearer ${token}`, "X-Workspace-Id": spState.workspaceId };
    const connectionsResponse = await request.get(`${CP_URL}/api/v1/provider-connections`, {
        headers,
    });
    expect(connectionsResponse.status(), await connectionsResponse.text()).toBe(200);
    const connection = pickChatConnection(
        ((await connectionsResponse.json()) as { connections?: unknown[] }).connections ?? [],
    );
    expect(connection, "a READY chat provider connection must exist on this stack").toBeTruthy();

    let template: { id: string; version: number } | null = null,
        templateLayer = "";
    for (const layer of ["user", "workspace", "instance"]) {
        const catalog = await request.get(
            `${CP_URL}/api/v1/config/model-config?layer=${encodeURIComponent(layer)}`,
            { headers },
        );
        if (catalog.status() !== 200) continue;
        const candidates = publishedTemplates(parseTemplateCatalog(await catalog.json()), {
            apiTypeId: connection.apiTypeId,
            apiTypeVersion: connection.apiTypeVersion,
        });
        if (candidates.length > 0) {
            template = candidates[0]!;
            templateLayer = layer;
            break;
        }
    }
    expect(template, "a published api-request template must exist on this stack").toBeTruthy();

    const modelsResponse = await request.get(`${CP_URL}/api/v1/models`, { headers });
    const models =
        modelsResponse.status() === 200
            ? (((await modelsResponse.json()) as { models?: unknown[] }).models ?? [])
            : [];

    return {
        providerConnectionId: connection.id,
        modelProvider: connection.providerId ?? "custom-openai-compatible",
        modelName: pickModelName(connection, models) ?? "",
        contextTemplateLayer: templateLayer,
        contextTemplateId: template!.id,
        contextTemplateVersion: template!.version,
    };
}
export let headedToken = "";

/**
 * 自足场景的 API 凭证**helper 内部自取**（不依赖任何场景先跑）。
 * 用 bootstrap 账号走 API login（response.accessToken），run 级缓存；
 * UI 场景仍各自 loginViaForm（那是页面状态，不是 API 凭证）。
 */
export async function headedApiToken(): Promise<string> {
    if (headedToken) return headedToken;
    const response = await fetch(`${CP_URL}/api/v1/auth/login`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ identifier: GOLDPATH_EMAIL, password: GOLDPATH_PASSWORD }),
    });
    expect(response.ok, `API login failed: ${response.status}`).toBe(true);
    const body = (await response.json()) as { accessToken?: string };
    headedToken = body.accessToken ?? "";
    expect(headedToken, "API login must return accessToken").not.toBe("");
    return headedToken;
}

/** 缺工作区 ⇒ 自建（可验证：新 id 不在创建前的列表里）。 */
export async function ensureWorkspace(request: APIRequestContext, token: string): Promise<void> {
    if (spState.workspaceId) return;
    const before = await request.get(`${CP_URL}/api/v1/workspaces`, {
        headers: { Authorization: `Bearer ${token}` },
    });
    expect(before.status(), await before.text()).toBe(200);
    const beforeIds = ((await before.json()) as Array<{ id: string }>).map((item) => item.id);
    spState.workspaceId = await createDirectAttachWorkspace(request, token);
    expect(
        beforeIds,
        "the spec must run in a workspace it created, not a leftover one",
    ).not.toContain(spState.workspaceId);
}

/** 缺 agent principal ⇒ 在专属工作区里自建（模型意图显式给 mock/gpt-5，名字不带空格）。 */
export async function ensureAgentPrincipal(
    request: APIRequestContext,
    token: string,
): Promise<void> {
    if (spState.agentParticipantId) return;
    spState.agentParticipantId = await provisionWorkspaceAgentPrincipal(
        request,
        { accessToken: token, workspaceId: spState.workspaceId },
        {
            name: agentName("HeadedParticipants", randomUUID().slice(0, 8)),
            actions: ["read"],
            defaultModelProvider: "mock",
            defaultModelName: "gpt-5",
        },
    );
}

/**
 * 缺 READY chat connection ⇒ 用 CLI 准备函数补齐（幂等断言：已有则复用不新建）。
 *
 * 第一个参数保留位置但不使用（`_token`）：CLI 用 `--email`/`--password-env` 自己取凭据，
 * 不需要页面 token，因此调用方无需改动。
 *
 * **readiness 轮询**：`prepareConnection` 在
 * 「连接已存在但缺目标模型」时会 PATCH `manualModels`，而 PATCH 会让连接重新进入
 * `VERIFYING`（CP 异步复验）—— 只查一次状态就断言 READY 时，冷栈上会拿到
 * `VERIFYING`（`the prepared connection must be READY`，Expected READY / Received VERIFYING）。
 * 这里**轮询到 READY**：非终态（`UNVERIFIED`/`VERIFYING`）继续等，**终态**
 * （`INVALID_CREDENTIALS`/`UNREACHABLE`/`DISABLED`）立即失败，不浪费超时预算；
 * 超时预算沿用 `XIHE_E2E_READY_TIMEOUT_MS` 覆盖机制。
 */
export async function participantsDiagnostics(page: Page): Promise<string> {
    const count = async (testId: string) => page.getByTestId(testId).count();
    return (
        `url=${page.url()} ` +
        `membersTab=${await count("dock-tab-members")} ` +
        `panel=${await count("session-participants-panel")} ` +
        `rows=${await page.locator('[data-testid^="participant-row-"]').count()} ` +
        `empty=${await count("participants-empty")} ` +
        `forbidden=${await count("participants-forbidden")}`
    );
}

export function rowOf(id: string) {
    return `[data-testid="participant-row-${id}"]`;
}
