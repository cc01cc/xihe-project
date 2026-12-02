import { DEFAULT_MOCK_ALLOW, expect, test } from "./helpers/mock-test";
import { setupMockAuth, setupMockSessions } from "./helpers/auth";
import { MATRIX_AGENT_ALPHA, MATRIX_OWNER, setupMockParticipants } from "./helpers/session-matrix";
import { EXPECT_TIMEOUT_MS } from "../timeouts";

/**
 * task-1741 / D-1995: model binding is not a Session property.
 *
 * - no TO/CC: the message is posted even when no model/connection exists;
 * - TO an Agent with no default model: fail before `/chat` and say the Agent configuration is wrong;
 * - auto-bind patches only the Agent's default model intent, then replays the original send.
 */
const SESSION_ID = "c1-provider-binding-guide";
const AGENT_PRINCIPAL_ID = "agent-alpha";
const BRANCH_ID = "00000000-0000-4000-8000-000000000001";

test.use({
    mockAllow: [...DEFAULT_MOCK_ALLOW, String.raw`agent-principals`],
});

function participantsWithoutModel() {
    return [
        MATRIX_OWNER,
        {
            ...MATRIX_AGENT_ALPHA,
            principalId: AGENT_PRINCIPAL_ID,
            defaultModelProvider: null,
            defaultModelName: null,
        },
    ];
}

function readyDeepseekConnection() {
    return {
        id: "connection-deepseek-default",
        providerId: "deepseek",
        connectionKey: "default",
        apiTypeId: "openai-chat",
        apiTypeVersion: 1,
        operation: "chat",
        label: "DeepSeek default",
        scope: "USER",
        modelDiscovery: "curated",
        manualModels: [],
        hasKey: true,
        enabled: true,
        status: "READY",
        revision: 1,
    };
}

async function selectAgentTo(page: Parameters<typeof setupMockAuth>[0]) {
    const field = page.getByTestId("to-targets-input");
    await expect(field).toBeVisible();
    await field.fill("Agent Alpha");
    await field.press("Enter");
    await expect(
        page.getByTestId("to-targets-chip").filter({ hasText: "Agent Alpha" }),
    ).toBeVisible();
}

test.describe("task-1741: Agent model configuration guard", () => {
    test("no TO/CC sends and persists even when the session has no model", async ({ page }) => {
        await setupMockAuth(page);
        await setupMockSessions(page, {
            sessions: [
                {
                    id: SESSION_ID,
                    title: "Plain message",
                    providerConnectionId: null,
                },
            ],
        });
        await setupMockParticipants(page, SESSION_ID, {
            participants: participantsWithoutModel(),
        });

        const chatBodies: Array<Record<string, unknown>> = [];
        await page.route("**/api/v1/chat", async (route) => {
            chatBodies.push(route.request().postDataJSON() as Record<string, unknown>);
            await route.fulfill({
                status: 202,
                contentType: "application/json",
                body: JSON.stringify({
                    status: "message_only",
                    sessionId: SESSION_ID,
                    runId: null,
                    messageId: "message-plain-1741",
                }),
            });
        });
        await page.route(`**/api/v1/sessions/${SESSION_ID}/messages*`, async (route) => {
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    messages: [
                        {
                            id: "message-plain-1741",
                            sessionId: SESSION_ID,
                            branchId: BRANCH_ID,
                            role: "user",
                            content: "plain message without a model",
                            createdAt: "2026-12-02T10:00:00Z",
                            runId: null,
                        },
                    ],
                    items: [],
                }),
            });
        });

        await page.goto(`/workbench/11111111-1111-4111-8111-111111111111/session/${SESSION_ID}`);
        const textarea = page.locator('[data-testid="chat-input"]');
        await expect(textarea).toBeVisible();
        await textarea.fill("plain message without a model");
        await textarea.press("Enter");

        await expect(page.locator("text=plain message without a model")).toBeVisible({
            timeout: EXPECT_TIMEOUT_MS,
        });
        await expect(page.getByTestId("provider-binding-guide-body")).toHaveCount(0);
        expect(chatBodies).toHaveLength(1);
        expect(chatBodies[0]).not.toHaveProperty("toParticipantIds");
    });

    test("TO an Agent with no default model blocks /chat with Agent-config copy", async ({
        page,
    }) => {
        await setupMockAuth(page);
        await setupMockSessions(page, {
            sessions: [{ id: SESSION_ID, title: "Agent without model" }],
        });
        await setupMockParticipants(page, SESSION_ID, {
            participants: participantsWithoutModel(),
        });

        let chatCalls = 0;
        await page.route("**/api/v1/chat", async (route) => {
            chatCalls += 1;
            await route.fulfill({
                status: 202,
                contentType: "application/json",
                body: JSON.stringify({
                    status: "message_only",
                    sessionId: SESSION_ID,
                    runId: null,
                }),
            });
        });

        await page.goto(`/workbench/11111111-1111-4111-8111-111111111111/session/${SESSION_ID}`);
        await selectAgentTo(page);
        const textarea = page.locator('[data-testid="chat-input"]');
        await textarea.fill("run the agent");
        await textarea.press("Enter");

        const guide = page.getByTestId("provider-binding-guide-body");
        await expect(guide).toBeVisible();
        await expect(page.getByText("智能体配置存在问题")).toBeVisible();
        await expect(guide).toContainText("Agent Alpha");
        await expect(guide).toContainText("缺少可解析的默认模型");
        await expect(page.getByTestId("provider-binding-guide-retry")).toHaveCount(0);
        expect(chatCalls).toBe(0);
    });

    test("auto-bind patches the Agent default, then replays the original message", async ({
        page,
    }) => {
        await page.addInitScript(() => {
            localStorage.setItem(
                "xihe-config-merged",
                JSON.stringify({
                    "model-config": {
                        profile: JSON.stringify({
                            providerId: "deepseek",
                            connectionKey: "default",
                            model: "deepseek-flash",
                        }),
                    },
                }),
            );
        });
        await setupMockAuth(page);
        await setupMockSessions(page, {
            sessions: [{ id: SESSION_ID, title: "Agent auto-bind" }],
        });
        await setupMockParticipants(page, SESSION_ID, {
            participants: participantsWithoutModel(),
        });
        await page.route("**/api/v1/provider-connections", async (route) => {
            if (route.request().method() !== "GET") return route.fallback();
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({ connections: [readyDeepseekConnection()] }),
            });
        });
        await page.route("**/api/v1/config/model-config**", async (route) => {
            if (route.request().method() !== "GET") return route.fallback();
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    profile: JSON.stringify({
                        providerId: "deepseek",
                        connectionKey: "default",
                        model: "deepseek-flash",
                    }),
                }),
            });
        });

        let patchAttempts = 0;
        const patchBodies: Array<Record<string, unknown>> = [];
        await page.route(`**/api/v1/agent-principals/${AGENT_PRINCIPAL_ID}`, async (route) => {
            if (route.request().method() !== "PATCH") return route.fallback();
            patchBodies.push(route.request().postDataJSON() as Record<string, unknown>);
            patchAttempts += 1;
            if (patchAttempts === 1) {
                await route.fulfill({
                    status: 503,
                    contentType: "application/problem+json",
                    body: JSON.stringify({
                        type: "https://xihe.dev/problems/service-unavailable",
                        title: "Service Unavailable",
                        status: 503,
                        code: "SERVICE_UNAVAILABLE",
                        detail: "temporary provider update failure",
                        requestId: "req-1741-patch",
                    }),
                });
                return;
            }
            await route.fulfill({
                status: 200,
                contentType: "application/json",
                body: JSON.stringify({
                    principalId: AGENT_PRINCIPAL_ID,
                    defaultModelProvider: "deepseek",
                    defaultModelName: "deepseek-flash",
                    allowedModels: null,
                    hooks: null,
                    contextPolicy: null,
                    delegationPolicy: null,
                    systemPrompt: null,
                }),
            });
        });

        const chatBodies: Array<Record<string, unknown>> = [];
        await page.route("**/api/v1/chat", async (route) => {
            chatBodies.push(route.request().postDataJSON() as Record<string, unknown>);
            await route.fulfill({
                status: 202,
                contentType: "application/json",
                body: JSON.stringify({
                    status: "accepted",
                    sessionId: SESSION_ID,
                    runId: "run-1741-auto-bind",
                    messageId: "message-1741-auto-bind",
                }),
            });
        });

        await page.goto(`/workbench/11111111-1111-4111-8111-111111111111/session/${SESSION_ID}`);
        await selectAgentTo(page);
        const textarea = page.locator('[data-testid="chat-input"]');
        await textarea.fill("prepare from the original message");
        await textarea.press("Enter");

        await expect(page.getByTestId("provider-binding-guide-body")).toBeVisible();
        expect(chatBodies).toHaveLength(0);
        await page.getByTestId("provider-binding-guide-retry").click();

        await expect(page.getByText(/已补齐智能体默认模型/)).toBeVisible();
        await expect(page.getByTestId("provider-binding-guide-body")).toHaveCount(0);
        await expect.poll(() => chatBodies.length).toBe(1);
        expect(chatBodies[0]).toMatchObject({
            content: "prepare from the original message",
            sessionId: SESSION_ID,
            toParticipantIds: [MATRIX_AGENT_ALPHA.participantId],
        });
        expect(patchBodies).toHaveLength(2);
        expect(patchBodies[1]).toEqual({
            defaultModelProvider: "deepseek",
            defaultModelName: "deepseek-flash",
        });
    });
});
