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
            let sessionId = "";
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
                // task-1655：概览页的「新建会话」要求用户层 llm profile 能解析到一条 READY
                // 连接（否则在 CTA 处就弹「没有可用的模型连接」，选择器根本不开）。连接只是
                // 一半，profile 指向它才是可解析的默认模型。
                const profile = await request.put(
                    `${GOLDPATH_CP_URL}/api/v1/config/user/model-config`,
                    {
                        headers: goldPathHeaders(account, workspaceId),
                        data: {
                            profile: JSON.stringify({
                                providerId: "openai",
                                connectionKey: "default",
                                model: "fake-openai",
                            }),
                        },
                    },
                );
                expect(profile.status(), await profile.text()).toBe(200);
                principalId = await provisionWorkspaceAgentPrincipal(
                    request,
                    { accessToken: account.accessToken, workspaceId },
                    {
                        name: agentName("GoldPathReply", nonce),
                        defaultModelProvider: "openai",
                        defaultModelName: "fake-openai",
                    },
                );
                // 工作区没有任何 Agent 是「默认」时，概览 CTA 只会提示缺模型连接并要求先
                // 「选择智能体」；本 spec 的夹具 Agent 自带 openai/fake-openai 意图，把它设为
                // 默认即可让真实入口一步建会话（产品支持的显式绑定，不是绕过断言）。
                const setDefault = await request.put(
                    `${GOLDPATH_CP_URL}/api/v1/workspaces/${workspaceId}/agents/${principalId}/default`,
                    { headers: goldPathHeaders(account, workspaceId) },
                );
                // CP `WorkspaceAgentController` answers this binding with `204 No Content`;
                // a `200` assertion was the stale contract, not a product failure.
                expect(setDefault.status(), await setDefault.text()).toBe(204);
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
                sessionId = await createSessionThroughUi(
                    page,
                    workspaceId,
                    principalId,
                    ledger,
                    account,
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
                    sessionId,
                    account,
                    workspaceId,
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
