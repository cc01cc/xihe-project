// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
import { generateE2EPassword } from "./helpers/password";
import { seedUserGrant } from "./helpers/user-grants";
import {
    ensureAgentWorkspaceBinding,
    getRootBranchId,
    waitForControlPlaneAgentReady,
} from "./helpers/journey";
import { expect, test, type APIRequestContext, type Page } from "@playwright/test";
import { expectPlatformScreenshot } from "../helpers/visual";
import { ensureWorkspace } from "./helpers/workspace";
import { ensureFakeUserProvider } from "./helpers/fake-provider";
import { chooseFirstRekaOption } from "./helpers/reka-select";
import { LONG_TIMEOUT_MS, TEST_TIMEOUT_MS } from "../timeouts";
import { agentName } from "./helpers/agent-name";
import { seedUserAgentTemplate } from "./helpers/agent-template-fixture";
import { openAgentSessionSelector, selectChatRecipient } from "./helpers/agent-principal";

const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;
const LLM_MODE = process.env.XIHE_E2E_LLM_MODE ?? "mock";

test.describe.configure({ mode: "serial", retries: 0 });

async function createBoundAgent(
    request: APIRequestContext,
    options: {
        userId: string;
        workspaceId: string;
        headers: Record<string, string>;
        name: string;
        actionClass: "delete" | "write";
    },
): Promise<string> {
    const { userId, workspaceId, headers, name, actionClass } = options;
    seedUserGrant(userId, workspaceId, [
        { actionClass: "delete", resource: "*" },
        { actionClass: "write", resource: "*" },
    ]);
    // task-1914 / D-2013: templates live in `agent_templates`; the retired agent-config keys
    // answer 410. The preset comes from an isolated-DB seed because CP has no preset write face.
    const { templateId } = await seedUserAgentTemplate(request, headers, {
        userId,
        name,
        description: "Bounded Agent fixture for Host approval verification",
        systemPrompt: "Use only the Workspace tools provided by CP.",
        toolMode: "workspace",
        modelIntent: { provider: "openai", model: "fake-m2d-probe" },
        presetPermissions: [{ actionClass, resource: "*" }],
    });

    const principalResponse = await request.post(`${CP_URL}/api/v1/agent-principals`, {
        headers,
        // V280 不把模板的 modelIntent 写进主体默认模型（`PrincipalCreationSupport` 只认
        // create 请求上的 defaultModelProvider/Name）；缺了它 composer 的 provider 绑定门会
        // 拒绝「发送给 Agent」并提示"缺少可解析的默认模型"。
        data: {
            name,
            templateId,
            defaultModelProvider: "openai",
            defaultModelName: "fake-m2d-probe",
        },
    });
    expect(principalResponse.status(), await principalResponse.text()).toBe(201);
    const principalId = ((await principalResponse.json()) as { principalId: string }).principalId;
    const bindResponse = await request.put(
        `${CP_URL}/api/v1/workspaces/${workspaceId}/agents/${principalId}`,
        {
            headers,
            data: { permissions: [{ actionClass, resource: "*" }] },
        },
    );
    expect(bindResponse.status(), await bindResponse.text()).toBe(200);
    const agentsResponse = await request.get(`${CP_URL}/api/v1/workspaces/${workspaceId}/agents`, {
        headers,
    });
    expect(agentsResponse.status(), await agentsResponse.text()).toBe(200);
    // PLAN-0622 M1.2 冻结信封：GET /workspaces/{id}/agents 返回 `{agents:[…]}`（AgentPrincipalController
    // 的 /agents 面），不再是裸数组；按信封取列表再比对。
    const agentsBody = (await agentsResponse.json()) as { agents: Array<{ principalId: string }> };
    expect(agentsBody.agents.map((agent) => agent.principalId)).toContain(principalId);
    return principalId;
}

async function submitChat(page: Page, prompt: string): Promise<string> {
    const posted = page.waitForResponse(
        (response) =>
            response.url().endsWith("/api/v1/chat") && response.request().method() === "POST",
    );
    await page.locator("textarea").fill(prompt);
    await page.getByTestId("chat-send-button").click();
    const response = await posted;
    expect(response.status(), await response.text()).toBe(202);
    const body = (await response.json()) as { runId?: string };
    expect(body.runId).toBeTruthy();
    return body.runId!;
}

// Single serial test on purpose: the Agent keeps a process-level MCP workspace
// binding (PLAN-262 boundary), so the approve → reject → persistence flow must
// share one registered user/workspace and one browser session. Retries create
// a fresh workspace via the in-test register and cannot reuse the same Agent.
test("@host Chat approval — approve, reject and persistence in one flow", async ({
    page,
    request,
}) => {
    test.skip(LLM_MODE !== "approval", "approval dialog flow requires XIHE_E2E_LLM_MODE=approval");
    test.setTimeout(TEST_TIMEOUT_MS);

    const password = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();
    const reg = await request.post(`${CP_URL}/api/v1/auth/register`, {
        data: { email: `approval-real-${Date.now()}@test.com`, password, name: "ApprovalReal" },
    });
    expect([200, 201], `register failed: ${reg.status()} ${await reg.text()}`).toContain(
        reg.status(),
    );
    const auth = await reg.json(),
        authToken: string = auth.accessToken,
        wsId = await ensureWorkspace(request, auth.accessToken);
    // PLAN-0670 M2d（与 bl328 同一决定性修复）：UI「创建 agent 会话」要求该用户已有 READY 的
    // provider 连接 + user 层 llm profile；缺了会在 `POST /workspaces/{id}/sessions` 报
    // `No usable provider connection matches the profile`，chat-input 永远不出现。
    await ensureFakeUserProvider(request, { accessToken: authToken, workspaceId: wsId });
    const authHeaders = {
        Authorization: `Bearer ${authToken}`,
        "Content-Type": "application/json",
        // fixture-only: 带 X-Workspace-Id = 工作区门（MANAGE_WORKSPACE_AGENTS）。PLAN-0750 M1 起
        // 缺头 = 用户级门（CREATE_OWN_AGENT ⇒ 201 / 缺原子 403），不再有 409 上下文前置。
        "X-Workspace-Id": wsId,
    };

    const meResponse = await request.get(`${CP_URL}/api/v1/auth/me`, { headers: authHeaders });
    expect(meResponse.ok(), await meResponse.text()).toBe(true);
    const userId = ((await meResponse.json()) as { id: string }).id;
    const approvalAgentName = agentName("Approval", userId);
    await createBoundAgent(request, {
        userId,
        workspaceId: wsId,
        headers: authHeaders,
        // CP pins agent names to ^[A-Za-z\u4e00-\u9fff][A-Za-z0-9\u4e00-\u9fff]*$ (D-v23);
        // "Approval Agent" was a 400 INVALID_NAME_FORMAT before it ever reached the approval flow.
        name: approvalAgentName,
        actionClass: "delete",
    });

    // PLAN-0369: single-binding Agent — rebind before the workspace-tool chat.
    await ensureAgentWorkspaceBinding(wsId);
    await waitForControlPlaneAgentReady(request, authHeaders);

    await page.addInitScript((t) => localStorage.setItem("xihe-token", t), authToken);
    await page.addInitScript(
        (raw) => localStorage.setItem("xihe-user", raw),
        JSON.stringify({ workspaceId: wsId }),
    );
    await page.addInitScript((ws) => localStorage.setItem("xihe-workspace", JSON.stringify(ws)), {
        id: wsId,
        name: "Default Workspace",
    });

    // task-34 / task-1655: the workspace container is `/workbench/:id`; `/workspace` is only the
    // legacy module entry (it redirects to the picker) and `/workspace/:id` is a 404.
    await page.goto("/workbench/" + wsId, { waitUntil: "load" });
    // task-1564 / D-1963: the workspace overview no longer renders `workspace-create-session`
    // (that id only exists in a `session-empty` surface). The shipped create entry is the
    // sidebar/toolbar "new chat" + agent picker, which `openAgentSessionSelector` drives.
    await openAgentSessionSelector(page);
    const agentSelect = page.getByTestId("workspace-agent-principal-select");
    await expect(agentSelect).toBeVisible();
    // BL-547（task-175）：reka Select —— native index 选择改为点第一项。
    await chooseFirstRekaOption(page, agentSelect);
    await page.getByTestId("workspace-create-agent-session").click();
    const textarea = page.locator("textarea");
    await expect(textarea).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    // 产品默认不选 TO ⇒ 消息只落库、不建 run；显式选中 Agent 才能拿到 runId 与审批卡。
    await selectChatRecipient(page, approvalAgentName);
    const modal = page.locator('[data-testid="modal-content"]');

    // Phase 1 — approve: modal shows action/details, decision lands, agent answers.
    const approvedRunId = await submitChat(page, "please delete README.md");
    await expect(modal).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await expect(modal.locator("text=delete file")).toBeVisible();
    await expect(modal.locator("text=README.md")).toBeVisible();
    await expectPlatformScreenshot(page, "approval-real-modal.png", {
        // task-365 F：工具栏「当前智能体」chip 已删（D-1167 ④），mask 里那项一并移除，
        // 否则 getByTestId 找不到元素会让快照本身失败。
        mask: [page.locator("time")],
    });
    await modal.locator('[data-testid="approval-approve"]').click();
    await expect(modal).toBeHidden({ timeout: LONG_TIMEOUT_MS });
    await expect(page.locator("text=Approval received.").first()).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });

    // Phase 2 — reject: terminal APPROVAL_REJECTED error is visible.
    await expect(textarea).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    const rejectedRunId = await submitChat(page, "please delete README.md again");
    expect(rejectedRunId).not.toBe(approvedRunId);
    await expect(modal).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await modal.locator('[data-testid="approval-reject"]').click();
    await expect(modal).toBeHidden({ timeout: LONG_TIMEOUT_MS });
    await expect(page.locator("text=APPROVAL_REJECTED").first()).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });

    // Phase 3 — persistence: reload restores history, no stale approval modal,
    // and the session transcript keeps user + assistant messages.
    await page.reload({ waitUntil: "load" });
    await expect(page.locator("textarea")).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await expect(page.locator('[data-testid="modal-content"]')).toBeHidden();

    const sessionsRes = await request.get(`${CP_URL}/api/v1/sessions`, { headers: authHeaders });
    expect(sessionsRes.ok()).toBeTruthy();
    const sessions = (await sessionsRes.json()) as { sessions: Array<{ id: string }> };
    expect(sessions.sessions.length).toBeGreaterThan(0);
    const sid = sessions.sessions[0].id,
        branchId = await getRootBranchId(request, sid, authHeaders);
    const messagesRes = await request.get(
        `${CP_URL}/api/v1/sessions/${sid}/messages?branchId=${branchId}`,
        { headers: authHeaders },
    );
    expect(messagesRes.ok()).toBeTruthy();
    const messages = (await messagesRes.json()) as Array<{ role: string; content: string }>;
    const roles = messages.map((m) => m.role.toUpperCase());
    expect(roles).toContain("USER");
    expect(roles).toContain("ASSISTANT");
    const approvalsRes = await request.get(`${CP_URL}/api/v1/events?sessionId=${sid}`, {
        headers: { Authorization: `Bearer ${authToken}` },
    });
    expect(approvalsRes.status(), "sse replay endpoint reachable").toBe(200);
});
