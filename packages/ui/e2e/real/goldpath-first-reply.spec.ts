// timeout-exempt: real-stack login -> workspace -> agent -> session -> first reply exceeds the default 30 s test budget
import { expect, test } from "@playwright/test";
import { agentName } from "./helpers/agent-name";
import {
    ensureUserDefaultFakeConnection,
    provisionWorkspaceAgentPrincipal,
} from "./helpers/agent-principal";
import { createDirectAttachWorkspace } from "./helpers/workspace";
import {
    createSessionThroughUi,
    enterPreparedWorkbench,
    expectAssistantReply,
    expectReplyPersistsAfterReload,
    GOLDPATH_CP_URL,
    GoldPathLedger,
    goldPathHeaders,
    loginThroughForm,
    registerGoldPathAccount,
    sendFirstMessage,
    waitForRunSucceeded,
} from "./helpers/goldpath";
import { ensureAgentWorkspaceBinding, waitForControlPlaneAgentReady } from "./helpers/journey";
import { EXPECT_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";

test.describe.configure({ mode: "serial", retries: 0 });

test.describe("@host task-1662 gold path — login to first assistant reply", () => {
    test.setTimeout(LONG_TIMEOUT_MS * 5);

    test("logs in through the form and gets the first assistant reply without token injection", async ({
        page,
        request,
    }) => {
        const ledger = new GoldPathLedger();
        try {
            const nonce = `${Date.now().toString(36)}${Math.random().toString(36).slice(2, 8)}`;
            let workspaceId = "";
            let principalId = "";
            const account = await registerGoldPathAccount(request, `task1662-reply-${nonce}`);

            await test.step("create isolated workspace and Agent fixture", async () => {
                expect(
                    process.env.XIHE_FAKE_LLM_PORT,
                    "task-1662 needs the e2e-host fake LLM port",
                ).toBeTruthy();
                workspaceId = await createDirectAttachWorkspace(request, account.accessToken);
                await ensureUserDefaultFakeConnection(request, {
                    accessToken: account.accessToken,
                    workspaceId,
                });
                principalId = await provisionWorkspaceAgentPrincipal(
                    request,
                    { accessToken: account.accessToken, workspaceId },
                    {
                        name: agentName("GoldPathReply", nonce),
                        defaultModelProvider: "openai",
                        defaultModelName: "fake-openai",
                    },
                );
            });

            await test.step("bind the Agent process to this workspace", async () => {
                await ensureAgentWorkspaceBinding(workspaceId);
                await waitForControlPlaneAgentReady(request, goldPathHeaders(account, workspaceId));
            });

            await test.step("login through the real form", async () => {
                await loginThroughForm(page, account, ledger);
            });

            await test.step("enter the workspace and create an Agent session", async () => {
                await enterPreparedWorkbench(page, workspaceId);
                const sessionId = await createSessionThroughUi(
                    page,
                    workspaceId,
                    principalId,
                    ledger,
                );
                const sessionResponse = await request.get(
                    `${GOLDPATH_CP_URL}/api/v1/sessions/${sessionId}`,
                    { headers: goldPathHeaders(account, workspaceId) },
                );
                expect(
                    sessionResponse.status(),
                    `session readback ${sessionResponse.status()}: ${await sessionResponse.text()}`,
                ).toBe(200);
                const session = (await sessionResponse.json()) as {
                    agentPrincipalId?: string;
                    workspaceId?: string;
                };
                expect(session.agentPrincipalId, "session must be bound to the Agent").toBe(
                    principalId,
                );
                expect(session.workspaceId, "session must stay inside the isolated workspace").toBe(
                    workspaceId,
                );
            });

            let runId = "";
            let replyText = "";
            await test.step("send the first message and wait for the assistant", async () => {
                runId = await sendFirstMessage(
                    page,
                    `task-1662 gold path ${nonce}: reply with a short confirmation.`,
                    ledger,
                );
                await expectAssistantReply(page);
                await waitForRunSucceeded(request, account, workspaceId, runId);
                replyText = await expectAssistantReply(page);
                expect(replyText, "assistant first reply must not be blank").toMatch(/\S/);
            });

            await test.step("reload and verify the reply is durable", async () => {
                await expect(page).toHaveURL(
                    new RegExp(`/workbench/${workspaceId}/session/[0-9a-f-]{36}$`, "i"),
                );
                await expectReplyPersistsAfterReload(page, replyText);
                await expect(page.getByTestId("message-error")).toHaveCount(0);
            });

            await expect(page.getByTestId("chat-input")).toBeVisible({
                timeout: EXPECT_TIMEOUT_MS,
            });
        } catch (cause) {
            await ledger.attachOnFailure(test.info(), page, cause);
            throw cause;
        }
    });
});
