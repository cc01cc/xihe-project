/**
 * Guidance 真实链路夹具（原 `guidance-approval-agent.ts` 与 `guidance-session.ts` 合册）。
 *
 * `registerAndCreateGuidanceSession()` 把「注册 → 建工作区 → 造 approval 模式 Agent →
 * 开 Session → 发一轮直到 Run 停在 `awaiting_approval`」一次性走完；`closeApprovalModal()`
 * 随后关掉审批弹窗，让独立的 Guidance 面板可点。两者共用同一个 `CP_URL`。
 *
 * 抽出来的理由：`guidance-ui.spec.ts` 与 guidance 竞态 journey 需要完全相同的前置，
 * 复制一份就会漂移。
 */
import { expect } from "@playwright/test";
import type { APIRequestContext, Page } from "@playwright/test";
import { seedUserGrantPermissions } from "./user-grants";
import { seedUserAgentTemplate } from "./agent-template-fixture";
import { generateE2EPassword } from "./password";
import { ensureWorkspace } from "./workspace";
import { createWorkspaceSessionWithPrincipal } from "./agent-principal";
import {
    ensureAgentWorkspaceBinding,
    ensureChatBinding,
    seedPage,
    waitForControlPlaneAgentReady,
} from "./journey";
import type { JourneyContext } from "./journey";
import { LONG_TIMEOUT_MS } from "../../timeouts";

export const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;

function seedApprovalGrant(userId: string, workspaceId: string) {
    seedUserGrantPermissions(userId, [
        { actionClass: "CREATE_ACCOUNT", resource: "*" },
        { actionClass: "CREATE_TEMPLATE", resource: "*" },
        { actionClass: "MANAGE_WORKSPACE_AGENTS", resource: workspaceId },
        { actionClass: "delete", resource: "*" },
        { actionClass: "write", resource: "*" },
    ]);
}

export async function createApprovalAgent(
    request: APIRequestContext,
    options: {
        userId: string;
        workspaceId: string;
        headers: Record<string, string>;
    },
): Promise<string> {
    const { userId, workspaceId, headers } = options;
    seedApprovalGrant(userId, workspaceId);
    // Template rows live in `agent_templates`; the agent-config keys
    // answer 410. Preset row is seeded directly (CP exposes no preset write face).
    const { templateId } = await seedUserAgentTemplate(request, headers, {
        userId,
        name: "GuidanceE2EAgent",
        description: "PLAN-0529/0530 host guidance fixture",
        systemPrompt: "Use only the Workspace tools provided by CP.",
        toolMode: "workspace",
        modelIntent: { provider: "openai", model: "fake-openai" },
        presetName: "Guidance E2E Role",
        presetPermissions: [
            { actionClass: "delete", resource: "*" },
            { actionClass: "write", resource: "*" },
        ],
    });
    // Creation takes the workspace context via header; the body carries no tier.
    const principalHeaders = { ...headers, "X-Workspace-Id": workspaceId };
    const principalResponse = await request.post(`${CP_URL}/api/v1/agent-principals`, {
        headers: principalHeaders,
        data: { name: "GuidanceE2EAgent", templateId },
    });
    expect(principalResponse.status(), await principalResponse.text()).toBe(201);
    const principalId = ((await principalResponse.json()) as { principalId: string }).principalId,
        bind = await request.put(
            `${CP_URL}/api/v1/workspaces/${workspaceId}/agents/${principalId}`,
            {
                headers,
                data: {
                    permissions: [
                        { actionClass: "delete", resource: "*" },
                        { actionClass: "write", resource: "*" },
                    ],
                },
            },
        );
    expect(bind.status(), await bind.text()).toBe(200);
    return principalId;
}

/**
 * Shared Host fixture: register a user, create an approval-mode
 * agent, open a Session in the real UI, and drive one chat turn until the Run is
 * parked in `awaiting_approval` (the only deterministic active-Run state the
 * fake LLM can reach).
 *
 * Extracted from `guidance-ui.spec.ts` so the race journey  reuses
 * the identical precondition instead of duplicating it.
 */
export interface GuidanceSessionFixture {
    authHeaders: Record<string, string>;
    workspaceId: string;
    sessionId: string;
    runId: string;
}

export async function registerAndCreateGuidanceSession(
    page: Page,
    request: APIRequestContext,
): Promise<GuidanceSessionFixture> {
    const password = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword(),
        register = await request.post(`${CP_URL}/api/v1/auth/register`, {
            data: {
                email: `guidance-ui-e2e-${Date.now()}@test.com`,
                password,
                name: "GuidanceUIE2E",
            },
        });
    expect([200, 201], await register.text()).toContain(register.status());
    const authBody = (await register.json()) as { accessToken: string; workspaceId: string };
    // registration no longer creates a workspace — create one explicitly.
    authBody.workspaceId = await ensureWorkspace(request, authBody.accessToken);
    const authHeaders = {
            Authorization: `Bearer ${authBody.accessToken}`,
            "Content-Type": "application/json",
        },
        me = await request.get(`${CP_URL}/api/v1/auth/me`, { headers: authHeaders });
    expect(me.status(), await me.text()).toBe(200);
    const userId = ((await me.json()) as { id: string }).id;

    const principalId = await createApprovalAgent(request, {
        userId,
        workspaceId: authBody.workspaceId,
        headers: authHeaders,
    });

    await ensureAgentWorkspaceBinding(authBody.workspaceId);
    await waitForControlPlaneAgentReady(request, authHeaders);
    seedPage(page, {
        authToken: authBody.accessToken,
        workspaceId: authBody.workspaceId,
    } as JourneyContext);
    await page.goto(`/workbench/${authBody.workspaceId}`, { waitUntil: "load" });
    const sessionId = await createWorkspaceSessionWithPrincipal(page, principalId);
    await ensureChatBinding(page, sessionId);

    const textarea = page.locator("textarea");
    await expect(textarea).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    const sent = page.waitForResponse(
        (response) =>
            response.url().endsWith("/api/v1/chat") && response.request().method() === "POST",
    );
    await textarea.fill("please delete README.md");
    await page.getByTestId("chat-send-button").click();
    const chatResponse = await sent;
    expect(chatResponse.status(), await chatResponse.text()).toBe(202);
    const runId = ((await chatResponse.json()) as { runId: string }).runId;
    expect(runId).toBeTruthy();

    // The approval modal only renders once CP reports awaiting_approval.
    await expect(page.locator('[data-testid="modal-content"]')).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });

    return { authHeaders, workspaceId: authBody.workspaceId, sessionId, runId };
}

/** Dismisses the approval modal so the independent Guidance panel is clickable. */
export async function closeApprovalModal(page: Page): Promise<void> {
    const modal = page.locator('[data-testid="modal-content"]');
    await modal.getByTestId("modal-close").click();
    await expect(modal).toBeHidden();
}
