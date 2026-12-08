// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
/**
 * BL-328 真栈复核（`@host` + **approval 车道**）：`Escape` 本地关闭审批卡后，
 * 焦点必须落到 `pending-approval-reopen-pill`；点 pill 重开 ⇒ 卡恢复。
 *
 * 产品依据：`ChatPanel.vue:312-322`（Escape/遮罩关闭后 `nextTick` 把焦点交给 `reopenPillRef`）、
 * `:1505-1517`（pill 本体）；组件层单测 `ChatPanel.spec.ts:514/600/626`。
 *
 * **夹具来源（照搬，不重写）**：`e2e/real/chat-follow-up-queue.spec.ts` 的
 * `createBoundAgent()` + `bootstrapSession()` 原文——那是本仓唯一在 approval 车道拿到过真审批卡的
 * 建会话路径（`ensureAgentWorkspaceBinding` → init script 三键 → `workspace-create-session` →
 * `selectOption` → `create-agent-session`，且**等 `agentSelect` 可见**而不是等 `chat-input`）。
 * 前两次自建版本失败的原因就是"照抄一半"（等错了元素），故本文件以照搬为准。
 *
 * 车道：`--llm-mode=approval`。**不用 env 前置 skip**（DEV-020 §3.6.1：`--llm-mode` 不经 env 透传，
 * env 门恒 skip ⇒ 低频路径静默腐烂）：改为运行时判定 —— 发消息后审批卡不出现即**红**，报错文案点名车道。
 * 焦点判据：headless 下 `document.activeElement` 可用，但报告须标注"未经 headed 复核"。
 */
import { randomUUID } from "node:crypto";

import { expect, test, type APIRequestContext, type Page, type Browser } from "@playwright/test";

import { ensureFakeUserProvider } from "./helpers/fake-provider";
import { generateE2EPassword } from "./helpers/password";
import { ensureWorkspace } from "./helpers/workspace";
import { seedUserGrant } from "./helpers/user-grants";
import {
    chooseWorkspacePrincipalById,
    openAgentSessionSelector,
    selectChatRecipient,
} from "./helpers/agent-principal";
import { seedUserAgentTemplate } from "./helpers/agent-template-fixture";
import {
    CP_URL,
    ensureAgentWorkspaceBinding,
    getRootBranchId,
    waitForControlPlaneAgentReady,
} from "./helpers/journey";
import { ACTION_TIMEOUT_MS, EXPECT_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";

test.describe.configure({ mode: "serial", retries: 0 });

// ── 以下两段照搬 `chat-follow-up-queue.spec.ts`（同车道唯一验证过的夹具）────────────────────

async function createBoundAgent(
    request: APIRequestContext,
    userId: string,
    workspaceId: string,
    headers: Record<string, string>,
): Promise<string> {
    seedUserGrant(userId, workspaceId, [{ actionClass: "delete", resource: "*" }]);
    // task-1914 / D-2013: template rows live in `agent_templates`; the retired agent-config keys
    // answer 410. Preset row is seeded directly (CP exposes no preset write face).
    const { templateId } = await seedUserAgentTemplate(request, headers, {
        userId,
        name: "FollowUpApprovalAgent",
        description: "Bounded Agent for real Follow-up queue verification",
        systemPrompt: "Use only the Workspace tools provided by CP.",
        toolMode: "workspace",
        modelIntent: { provider: "openai", model: "fake-m2d-probe" },
        presetName: "Follow-up Approval Role",
        presetPermissions: [{ actionClass: "delete", resource: "*" }],
    });

    const principalResponse = await request.post(`${CP_URL}/api/v1/agent-principals`, {
        headers,
        // V280 keeps the template's modelIntent declarative only: the principal default model has
        // to be sent on create, or the composer's provider guard refuses the addressed Agent.
        data: {
            name: "FollowUpApprovalAgent",
            templateId,
            defaultModelProvider: "openai",
            defaultModelName: "fake-m2d-probe",
        },
    });
    expect(principalResponse.status(), await principalResponse.text()).toBe(201);
    const principalId = ((await principalResponse.json()) as { principalId: string }).principalId;
    const bindResponse = await request.put(
        `${CP_URL}/api/v1/workspaces/${workspaceId}/agents/${principalId}`,
        { headers, data: { permissions: [{ actionClass: "delete", resource: "*" }] } },
    );
    expect(bindResponse.status(), await bindResponse.text()).toBe(200);
    return principalId;
}

interface BootstrapSession {
    headers: Record<string, string>;
    sessionId: string;
    branchId: string;
    principalId: string;
    workspaceId: string;
    accessToken: string;
}

async function bootstrapSession(request: APIRequestContext, page: Page): Promise<BootstrapSession> {
    const password = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();
    const register = await request.post(`${CP_URL}/api/v1/auth/register`, {
        data: {
            email: `bl328-${Date.now()}-${randomUUID().slice(0, 8)}@test.com`,
            password,
            name: "BL328 Approval E2E",
        },
    });
    expect([200, 201], `register failed: ${register.status()} ${await register.text()}`).toContain(
        register.status(),
    );
    const auth = (await register.json()) as { accessToken: string; workspaceId: string };
    // PLAN-0614: registration no longer creates a workspace; create one explicitly.
    auth.workspaceId = await ensureWorkspace(request, auth.accessToken);
    // **决定性修复**（A′ 窗口探针结论，runId 见报告）：必须先给该用户建 READY 的 fake provider，
    // 否则 UI「创建 agent 会话」的 `POST /workspaces/{id}/sessions` 不会成功，chat-input 永远不出现。
    // 探针两车道对照：加此行后 mock 与 approval **都返回 201 且 chatInput=ok**（原先"车道不支持"的推断被推翻）。
    await ensureFakeUserProvider(request, {
        accessToken: auth.accessToken,
        workspaceId: auth.workspaceId,
    });
    // 与照搬版唯一的差异（Lead 要求显式写清）：**加 `X-Workspace-Id`**。
    // 照搬版没有它，当时实测 `POST /agent-principals` 409 WORKSPACE_CONTEXT_REQUIRED
    //（runId host-1793912025131-e8a4）—— 说明那条 spec 的 approval 路径久未跑过。
    //（历史注记：PLAN-0750 M1 起缺头 = 用户级门 CREATE_OWN_AGENT，201/403，该 409 已成历史。）
    const headers = {
        Authorization: `Bearer ${auth.accessToken}`,
        "Content-Type": "application/json",
        "X-Workspace-Id": auth.workspaceId,
    };
    const me = await request.get(`${CP_URL}/api/v1/auth/me`, { headers });
    expect(me.ok(), await me.text()).toBeTruthy();
    const userId = ((await me.json()) as { id: string }).id;
    const principalId = await createBoundAgent(request, userId, auth.workspaceId, headers);

    await ensureAgentWorkspaceBinding(auth.workspaceId);
    await waitForControlPlaneAgentReady(request, headers);
    await page.addInitScript(
        (token) => localStorage.setItem("xihe-token", token),
        auth.accessToken,
    );
    await page.addInitScript(
        (value) => localStorage.setItem("xihe-user", value),
        JSON.stringify({ workspaceId: auth.workspaceId }),
    );
    await page.addInitScript(
        (workspace) => localStorage.setItem("xihe-workspace", JSON.stringify(workspace)),
        { id: auth.workspaceId, name: "Default Workspace" },
    );

    // task-34 / task-1655: `/workbench/:id` is the workspace container; `/workspace/:id` is a 404.
    await page.goto(`/workbench/${auth.workspaceId}`, { waitUntil: "domcontentloaded" });
    // task-1564 / D-1963: the overview page renders the shipped "new chat" entry, not the
    // retired `workspace-create-session` button (that id only exists inside a session-empty state).
    await openAgentSessionSelector(page);
    const agentSelect = page.getByTestId("workspace-agent-principal-select");
    await expect(agentSelect).toBeVisible();
    // BL-547（task-175）：reka Select —— 按 id 反查名字后点选项。
    await chooseWorkspacePrincipalById(page, agentSelect, principalId);
    await page.getByTestId("workspace-create-agent-session").click();
    await expect(page.getByTestId("chat-input")).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    // 产品默认不选 TO ⇒ 消息只落库、不建 run；显式选中 Agent 才能拿到 runId 与审批卡。
    await selectChatRecipient(page, "FollowUpApprovalAgent");

    const sessionResponse = await request.get(`${CP_URL}/api/v1/sessions`, { headers });
    expect(sessionResponse.ok(), await sessionResponse.text()).toBeTruthy();
    const sessions = ((await sessionResponse.json()) as { sessions: Array<{ id: string }> })
        .sessions;
    expect(sessions.length).toBeGreaterThan(0);
    const sessionId = sessions[0]!.id,
        branchId = await getRootBranchId(request, sessionId, headers);
    return {
        headers,
        sessionId,
        branchId,
        principalId,
        workspaceId: auth.workspaceId,
        accessToken: auth.accessToken,
    };
}

// ── BL-328 ────────────────────────────────────────────────────────────────────────────────

test("@host BL-328 Escape 关闭审批卡 ⇒ 焦点回到重开 pill；点 pill 重开", async ({
    page,
    request,
}) => {
    // 2026-11-06 第三次尝试（照搬 chat-follow-up-queue 的 createBoundAgent + bootstrapSession 原文，
    // runId host-1793912280382-ef55）：**同样卡在建会话段** —— 点「创建 agent 会话」后
    // `chat-input` 20 s 内不出现；且照搬版本身已失效（缺 `X-Workspace-Id`，直接 409
    // WORKSPACE_CONTEXT_REQUIRED，见上一轮 runId host-1793912025131-e8a4）。
    // ⇒ 结论修正：**needs "approval 车道 + 建会话段" 两条都跑通的夹具**，而该 spec 的 approval
    //    路径已长期未跑（`requireApprovalMode` 默认 skip），照搬不能解决。
    // 下一步（15–20 min）：用 `--llm-mode=mock` 下已验证的建会话（`ensureFakeUserProvider` +
    //    UI create-session，见 plan0678-skills-positive）先打通会话，再切 approval 车道跑同一段；
    //    或查 CP 侧 POST /sessions 在该车道的失败码（本轮日志无 2xx）。
    const session = await bootstrapSession(request, page);

    const approval = page.getByTestId("approval-modal-content");
    await page.getByTestId("chat-input").fill("please delete README.md");
    await page.getByTestId("chat-send-button").click();
    // task-78：原 try/catch ⇒ test.skip 已删。审批卡不出现就是缺陷（车道不符或 fake LLM 未走
    // delete 工具），必须红并点名车道要求，不能再以 skip 掩掉焦点判据。
    await expect(
        approval,
        "本用例需要 approval 车道（node scripts/e2e-host.mjs --llm-mode=approval）且 fake LLM 走 delete 工具：审批卡未出现",
    ).toBeVisible({ timeout: LONG_TIMEOUT_MS });

    // Escape ⇒ 本地关闭（不提交任何决定）
    await page.keyboard.press("Escape");
    await expect(approval).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });

    const pill = page.getByTestId("pending-approval-reopen-pill");
    await expect(pill).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    // 判据 1：焦点落在 pill 上（BL-328 的正题）
    await expect
        .poll(
            () =>
                page.evaluate(
                    () => (document.activeElement as HTMLElement | null)?.dataset.testid ?? "none",
                ),
            { timeout: ACTION_TIMEOUT_MS, intervals: [100, 250, 500] },
        )
        .toBe("pending-approval-reopen-pill");

    // 判据 2：点 pill 重开，卡恢复且焦点回到卡内
    await pill.click();
    await expect(approval).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    const focusInsideCard = await page.evaluate(() => {
        const active = document.activeElement as HTMLElement | null;
        const card = document.querySelector('[data-testid="approval-modal-content"]');
        return !!active && !!card && card.contains(active);
    });
    expect(
        focusInsideCard,
        "重开后焦点应位于审批卡内（headless 下此判据可信度下降，报告需标注）",
    ).toBe(true);

    console.log(
        `[bl328] OK workspace=${session.workspaceId} session=${session.sessionId} ` +
            `principal=${session.principalId} pillFocus=ok reopened=true focusInsideCard=true`,
    );
});

// ── BL-333（①②） + BL-360（③，回归用例）────────────────────────────────────────────────────

async function openApprovalOnBothPages(browser: Browser, request: APIRequestContext) {
    const context = await browser.newContext();
    const pageA = await context.newPage();
    const session = await bootstrapSession(request, pageA);

    const pageB = await context.newPage();
    await pageB.addInitScript(
        (token) => localStorage.setItem("xihe-token", token),
        session.accessToken,
    );
    await pageB.addInitScript(
        (value) => localStorage.setItem("xihe-user", value),
        JSON.stringify({ workspaceId: session.workspaceId }),
    );
    await pageB.addInitScript(
        (workspace) => localStorage.setItem("xihe-workspace", JSON.stringify(workspace)),
        { id: session.workspaceId, name: "Default Workspace" },
    );
    // task-34 / task-1655: the workspace container is `/workbench/:id`; `/workspace/:id` 404s.
    await pageB.goto(`/workbench/${session.workspaceId}/session/${session.sessionId}`, {
        waitUntil: "domcontentloaded",
    });
    await expect(pageB.getByTestId("chat-input")).toBeVisible({ timeout: LONG_TIMEOUT_MS });

    const approvalA = pageA.getByTestId("approval-modal-content");
    const approvalB = pageB.getByTestId("approval-modal-content");
    await pageA.getByTestId("chat-input").fill("please delete README.md");
    await pageA.getByTestId("chat-send-button").click();
    await expect(approvalA).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await expect(approvalB).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    return { context, pageA, pageB, session, approvalA, approvalB };
}

test("@host BL-333 A 页决定 ⇒ B 页卡片 1s 级消失且再点不发请求", async ({ browser, request }) => {
    const { context, pageA, pageB, session, approvalA, approvalB } = await openApprovalOnBothPages(
        browser,
        request,
    );

    const bDecisions: string[] = [];
    pageB.on("request", (req) => {
        const url = new URL(req.url());
        if (req.method() !== "POST") return;
        if (/\/api\/v1\/chat\/approvals\/[^/]+\/decision$/u.test(url.pathname))
            bDecisions.push(url.pathname);
    });

    const decidedAt = Date.now();
    await pageA.getByTestId("approval-approve").click();
    await expect(approvalA).toBeHidden({ timeout: LONG_TIMEOUT_MS });
    await expect(approvalB).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
    const elapsed = Date.now() - decidedAt;
    expect(
        elapsed,
        `B 页卡片应在 1s 级消失（实测 ${elapsed} ms；含轮询间隔，>1500ms 视为不达标）`,
    ).toBeLessThanOrEqual(1500);

    const pillB = pageB.getByTestId("pending-approval-reopen-pill");
    if (await pillB.isVisible().catch(() => false)) await pillB.click().catch(() => {});
    const approveB = pageB.getByTestId("approval-approve");
    if (await approveB.isVisible().catch(() => false)) await approveB.click().catch(() => {});
    await expect
        .poll(() => bDecisions.length, { timeout: EXPECT_TIMEOUT_MS, intervals: [250, 500] })
        .toBe(0);

    console.log(
        `[bl333] OK session=${session.sessionId} bCardHiddenMs=${elapsed} bDecisionRequests=${bDecisions.length}`,
    );
    await context.close();
});

test("@host BL-333 判据③ 远端决定后他页 chat-input 草稿保留（草稿先写、审批后到）", async ({
    browser,
    request,
}) => {
    // ⚠️ 2026-11-06 23:5x 诊断修正：**原判断（"远端决定清空草稿"）是错的**。
    // 探针证据：B 页在审批卡已打开时 `fill()`，`inputValue()` 立刻为 ""（`fillSeries=["0ms=\"\"", …]`），
    // 且 value setter 探针捕获到 **0 次写入** ⇒ 草稿从未进入 DOM（该状态下 composer 不接受输入），
    // 与"远端决定"无关。真实用户时序应是：**先在 B 写草稿 → 审批随后到来 → A 决定** ⇒ 草稿必须保留。
    const context = await browser.newContext();
    const pageA = await context.newPage();
    const session = await bootstrapSession(request, pageA);

    const pageB = await context.newPage();
    await pageB.addInitScript(
        (token) => localStorage.setItem("xihe-token", token),
        session.accessToken,
    );
    await pageB.addInitScript(
        (value) => localStorage.setItem("xihe-user", value),
        JSON.stringify({ workspaceId: session.workspaceId }),
    );
    await pageB.addInitScript(
        (workspace) => localStorage.setItem("xihe-workspace", JSON.stringify(workspace)),
        { id: session.workspaceId, name: "Default Workspace" },
    );
    // task-34 / task-1655: `/workspace/:id/...` is the retired module entry and redirects to the
    // workspace picker; the session page lives under `/workbench/:workspaceId/session/:sessionId`.
    await pageB.goto(`/workbench/${session.workspaceId}/session/${session.sessionId}`, {
        waitUntil: "domcontentloaded",
    });
    await expect(pageB.getByTestId("chat-input")).toBeVisible({ timeout: LONG_TIMEOUT_MS });

    // 正确时序：先在 B 页写草稿（此时无审批卡）
    const draft = `BL-360 draft ${Date.now().toString(36)}`;
    await pageB.getByTestId("chat-input").fill(draft);
    await expect(pageB.getByTestId("chat-input")).toHaveValue(draft, {
        timeout: EXPECT_TIMEOUT_MS,
    });

    // 然后 A 页才发需要审批的消息 ⇒ 两页出现审批卡
    const approvalA = pageA.getByTestId("approval-modal-content");
    const approvalB = pageB.getByTestId("approval-modal-content");
    await pageA.getByTestId("chat-input").fill("please delete README.md");
    await pageA.getByTestId("chat-send-button").click();
    await expect(approvalA).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await expect(approvalB).toBeVisible({ timeout: LONG_TIMEOUT_MS });

    const before = await pageB.evaluateHandle(() =>
        document.querySelector('[data-testid="chat-input"]'),
    );
    await pageA.getByTestId("approval-approve").click();
    await expect(approvalA).toBeHidden({ timeout: LONG_TIMEOUT_MS });
    await expect(approvalB).toBeHidden({ timeout: EXPECT_TIMEOUT_MS });
    const sameNode = await pageB.evaluate(
        (prev) => prev === document.querySelector('[data-testid="chat-input"]'),
        before,
    );
    const after = await pageB.getByTestId("chat-input").inputValue();
    console.log(
        `[bl360] session=${session.sessionId} sameDomNode=${sameNode} ` +
            `draftBefore=${JSON.stringify(draft)} draftAfter=${JSON.stringify(after)}`,
    );
    await expect(
        pageB.getByTestId("chat-input"),
        "远端决定后他页 chat-input 草稿必须保留（BL-333 判据③，正确时序）",
    ).toHaveValue(draft, { timeout: ACTION_TIMEOUT_MS });
    await context.close();
});
