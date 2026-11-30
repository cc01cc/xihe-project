// timeout-exempt: real-stack UI provider create + verify + reload stays above the default 30 s test budget
import { expect, test } from "@playwright/test";
import { createDirectAttachWorkspace } from "./helpers/workspace";
import {
    enterPreparedWorkbench,
    GOLDPATH_CP_URL,
    GoldPathLedger,
    goldPathHeaders,
    loginThroughForm,
    registerGoldPathAccount,
} from "./helpers/goldpath";
import { EXPECT_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../timeouts";

const PROVIDER_ID = "openai";
const FAKE_MODEL = "fake-openai";

test.describe.configure({ mode: "serial", retries: 0 });

test.describe("@host task-1662 gold path — provider connection verify READY", () => {
    test.setTimeout(LONG_TIMEOUT_MS * 2);

    test("creates and verifies an OpenAI-compatible provider connection through the UI", async ({
        page,
        request,
    }) => {
        const ledger = new GoldPathLedger();
        try {
            const fakeLlmPort = process.env.XIHE_FAKE_LLM_PORT ?? "";
            expect(fakeLlmPort, "task-1662 needs the e2e-host fake LLM port").toBeTruthy();
            const nonce = `${Date.now().toString(36)}${Math.random().toString(36).slice(2, 8)}`;
            const account = await registerGoldPathAccount(request, `task1662-provider-${nonce}`);
            const workspaceId = await createDirectAttachWorkspace(request, account.accessToken);
            const connectionKey = `goldpath-provider-${nonce}`;
            const label = `GoldPath Provider ${nonce}`;

            await test.step("login and open the user provider settings", async () => {
                await loginThroughForm(page, account, ledger);
                await enterPreparedWorkbench(page, workspaceId);
                await page.goto("/settings/user/llm-provider", { waitUntil: "load" });
                await expect(page.getByTestId("provider-hub")).toBeVisible({
                    timeout: LONG_TIMEOUT_MS,
                });
            });

            await test.step("select a provider and submit the connection form", async () => {
                await page.getByTestId("provider-hub-connect").click();
                await expect(page.getByTestId("provider-picker-modal")).toBeVisible({
                    timeout: LONG_TIMEOUT_MS,
                });
                await page.getByTestId(`provider-picker-${PROVIDER_ID}`).click();

                const modal = page.getByTestId("provider-connection-modal");
                await expect(modal).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
                await expect(
                    modal.locator('input[name="provider-scope"]'),
                    "new connections inherit the page scope; a scope selector must not return",
                ).toHaveCount(0);

                const form = modal.locator("form");
                await form.getByTestId("provider-connection-form-label").fill(label);
                await form.getByTestId("provider-connection-form-key").fill(connectionKey);
                await form.locator('input[type="password"]').first().fill("sk-fake-openai-key");
                await form
                    .locator('input[type="url"]')
                    .first()
                    .fill(`http://127.0.0.1:${fakeLlmPort}/openai/v1`);
                await form.getByTestId("provider-connection-field-discovery").click();
                await page.getByTestId("provider-connection-discovery-option-manual").click();
                await form.locator("textarea").first().fill(FAKE_MODEL);

                const createRequest = page.waitForRequest(
                    (req) =>
                        req.url().endsWith("/api/v1/provider-connections") &&
                        req.method() === "POST",
                );
                const createResponse = page.waitForResponse(
                    (response) =>
                        response.url().endsWith("/api/v1/provider-connections") &&
                        response.request().method() === "POST",
                );
                const verifyResponse = page.waitForResponse(
                    (response) =>
                        /\/api\/v1\/provider-connections\/[^/]+\/verify$/.test(
                            new URL(response.url()).pathname,
                        ) && response.request().method() === "POST",
                );
                await form.getByTestId("provider-connection-submit").click();

                const submitted = await createRequest;
                const submittedBody = submitted.postDataJSON() as {
                    providerId?: string;
                    scope?: string;
                    connectionKey?: string;
                    baseUrl?: string;
                    manualModels?: string[];
                };
                expect(submittedBody.providerId).toBe(PROVIDER_ID);
                expect(submittedBody.scope).toBe("USER");
                expect(submittedBody.connectionKey).toBe(connectionKey);
                expect(submittedBody.baseUrl).toBe(`http://127.0.0.1:${fakeLlmPort}/openai/v1`);
                expect(submittedBody.manualModels).toEqual([FAKE_MODEL]);

                const created = await createResponse;
                await ledger.record("provider-create", created);
                expect(created.status(), ledger.describe("provider-create")).toBe(201);

                const verified = await verifyResponse;
                await ledger.record("provider-verify", verified);
                expect(verified.status(), ledger.describe("provider-verify")).toBe(200);
                const verifiedBody = (await verified.json()) as {
                    connection?: { status?: string };
                };
                expect(
                    verifiedBody.connection?.status,
                    "provider verification must set READY",
                ).toBe("READY");
                await expect(modal).toBeHidden({ timeout: LONG_TIMEOUT_MS });
            });

            const article = page.locator(
                `[data-testid="provider-connection-${PROVIDER_ID}"][data-connection-key="${connectionKey}"]`,
            );
            await test.step("reload and verify the connection still exists", async () => {
                await expect(article).toBeVisible({ timeout: LONG_TIMEOUT_MS });
                await page.reload({ waitUntil: "load" });
                await expect(page.getByTestId("provider-hub")).toBeVisible({
                    timeout: LONG_TIMEOUT_MS,
                });
                await expect(article).toBeVisible({ timeout: LONG_TIMEOUT_MS });
                await expect(article).toContainText(label);

                const listed = await request.get(`${GOLDPATH_CP_URL}/api/v1/provider-connections`, {
                    headers: goldPathHeaders(account, workspaceId),
                });
                expect(
                    listed.status(),
                    `provider list ${listed.status()}: ${await listed.text()}`,
                ).toBe(200);
                const body = (await listed.json()) as {
                    connections?: Array<{
                        providerId?: string;
                        connectionKey?: string;
                        label?: string;
                        status?: string;
                    }>;
                };
                const persisted = (body.connections ?? []).find(
                    (connection) =>
                        connection.providerId === PROVIDER_ID &&
                        connection.connectionKey === connectionKey,
                );
                expect(persisted, "the UI-created connection must survive reload").toBeTruthy();
                expect(persisted?.label).toBe(label);
                expect(persisted?.status).toBe("READY");
            });
        } catch (cause) {
            await ledger.attachOnFailure(test.info(), page, cause);
            throw cause;
        }
    });
});
