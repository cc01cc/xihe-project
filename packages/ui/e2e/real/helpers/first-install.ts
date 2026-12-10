import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { expect, test, type APIRequestContext, type Page, type Response } from "@playwright/test";
import { LONG_TIMEOUT_MS, REAL_PROVIDER_POLL_MS } from "../../timeouts";
import { isSessionCreateRequest } from "./agent-principal";
import {
    GOLDPATH_CP_URL,
    goldPathHeaders,
    type GoldPathAccount,
    type GoldPathLedger,
} from "./goldpath";

export const FIRST_RUN_SEED_GROUPS = [
    "connections",
    "subjects",
    "grants",
    "defaultAgentSet",
    "workspace",
    "skills",
] as const;

export interface FirstRunSeedStatus {
    initialized?: boolean;
    pending?: boolean;
    groups?: Record<
        (typeof FIRST_RUN_SEED_GROUPS)[number],
        { status?: string; lastError?: string | null; finishedAt?: string | null }
    >;
    warnings?: string[];
}

export interface FirstRunCredentials {
    identifier: string;
    password: string;
}

export interface FirstRunProviderOptions {
    beforeFinish?: () => Promise<void>;
}

export interface ChatMessageWire {
    status?: string;
    sessionId?: string;
    messageId?: string;
    runId?: string | null;
    agentPrincipalId?: string | null;
}

interface LastResponse {
    step: number;
    label: string;
    method: string;
    path: string;
    status: number;
    at: string;
}

export interface OnboardingLayoutMeasurement {
    viewport: { width: number; height: number };
    shell: { width: number; height: number };
    dialog: { width: number; height: number } | null;
    dialogBodyScrollable: boolean;
    groupCount: number;
}

/**
 * task-1878: the first-install journey must bind visual density to real geometry.
 * Returns only layout numbers so the spec can assert width tiers without screenshots
 * becoming the sole evidence.
 */
export async function measureOnboardingLayout(
    page: Page,
    options: { dialog?: boolean; groups?: boolean } = {},
): Promise<OnboardingLayoutMeasurement> {
    return page.evaluate(
        ({ dialog, groups }) => {
            const rect = (element: Element | null) => {
                const box = element?.getBoundingClientRect();
                return box
                    ? { width: Math.round(box.width), height: Math.round(box.height) }
                    : null;
            };
            const shell = document.querySelector('[data-testid="onboarding-shell"]');
            const dialogElement = dialog
                ? document.querySelector('[data-testid="onboarding-mcp-runtime-confirm"]')
                : null;
            const body = dialog
                ? document.querySelector('[data-testid="onboarding-mcp-runtime-body"]')
                : null;
            return {
                viewport: { width: window.innerWidth, height: window.innerHeight },
                shell: rect(shell) ?? { width: 0, height: 0 },
                dialog: rect(dialogElement),
                dialogBodyScrollable: Boolean(body && body.scrollHeight > body.clientHeight + 1),
                groupCount: groups
                    ? document.querySelectorAll('[data-testid^="instance-mcp-catalog-group-"]')
                          .length
                    : 0,
            };
        },
        { dialog: options.dialog === true, groups: options.groups === true },
    );
}

/** Full-page visual evidence kept beside the JSON geometry in the Playwright report. */
export async function captureOnboardingScreenshot(
    page: Page,
): Promise<{ body: Buffer; contentType: "image/png" }> {
    return {
        body: await page.screenshot({ fullPage: true }),
        contentType: "image/png",
    };
}

/**
 * Failure evidence for task-1691. The spec must name the step, the last HTTP
 * response and the latest seed snapshot without dumping credentials or auth
 * material.
 */
export class FirstInstallTrace {
    step = 0;
    label = "not-started";
    seedStatus: FirstRunSeedStatus | null = null;
    sseStatus: number | null = null;
    lastResponse: LastResponse | null = null;
    readonly observations: LastResponse[] = [];

    enter(step: number, label: string): void {
        this.step = step;
        this.label = label;
    }

    install(page: Page): void {
        page.on("response", (response) => this.noteResponse("page", response));
    }

    noteResponse(label: string, response: Response): void {
        const method = response.request().method();
        const path = new URL(response.url()).pathname;
        if (!path.startsWith("/api/")) return;
        this.noteHttp(label, method, path, response.status());
        if (method === "GET" && path === "/api/v1/events") {
            this.sseStatus = response.status();
        }
    }

    noteHttp(label: string, method: string, path: string, status: number): void {
        const observation = {
            step: this.step,
            label,
            method,
            path,
            status,
            at: new Date().toISOString(),
        };
        this.lastResponse = observation;
        this.observations.push(observation);
        if (this.observations.length > 40) this.observations.shift();
    }

    failure(cause: unknown): Error {
        const detail = cause instanceof Error ? cause.message : String(cause);
        const failure = new Error(
            `[task-1691 step ${this.step} ${this.label}] ${detail}; ` +
                `lastResponse=${JSON.stringify(this.lastResponse)}; ` +
                `seedStatus=${JSON.stringify(this.seedStatus)}`,
        );
        if (cause instanceof Error && cause.stack) {
            failure.stack = `${failure.message}\nCaused by: ${cause.stack}`;
        }
        return failure;
    }

    snapshot() {
        return {
            step: this.step,
            label: this.label,
            seedStatus: this.seedStatus,
            sseStatus: this.sseStatus,
            lastResponse: this.lastResponse,
            observations: this.observations,
        };
    }
}

export async function readFirstRunAdministrator(
    page: Page,
    request: APIRequestContext,
    ledger: GoldPathLedger,
    trace: FirstInstallTrace,
    expectedLocale?: string,
): Promise<FirstRunCredentials> {
    const statusUrl = `${GOLDPATH_CP_URL}/api/v1/bootstrap/first-run-account/status`;
    const statusResponse = await request.get(statusUrl, { timeout: LONG_TIMEOUT_MS });
    trace.noteHttp("first-run-status", "GET", new URL(statusUrl).pathname, statusResponse.status());
    const statusBody = await statusResponse.text();
    expect(statusResponse.status(), `first-run status: ${statusBody}`).toBe(200);
    const status = JSON.parse(statusBody) as { pending?: boolean };
    if (status.pending !== true) {
        throw new Error(
            "precondition unmet: the target stack is not on the launcher first-run marker. " +
                "Start an empty packaged stack whose admin credential has not been acknowledged.",
        );
    }

    await page.goto("/", { waitUntil: "load" });
    if (expectedLocale) {
        await expect(page.locator("html")).toHaveAttribute("lang", expectedLocale);
    }
    const usernameInput = page.locator("#first-run-username");
    await expect(usernameInput).toBeVisible({ timeout: LONG_TIMEOUT_MS * 2 });
    const secret = page.locator("main code").first();
    const operatorProvided = page.getByText(
        /口令由部署配置提供，不会在此显示|password was provided in the deployment configuration/,
    );
    const alreadyDisclosed = page.getByText(
        /首启口令已披露或账号已改写|first-run password was already disclosed/,
    );
    await expect(
        secret.or(operatorProvided).or(alreadyDisclosed),
        "the first-run page must disclose the one-time password, state that the deployment supplied it, or name the consumed state",
    ).toBeVisible({ timeout: LONG_TIMEOUT_MS * 2 });
    if (await alreadyDisclosed.isVisible().catch(() => false)) {
        throw new Error(
            "precondition unmet: the first-run credential was already disclosed in this data root. " +
                "Start a fresh empty packaged stack; a restart does not recover the one-time password.",
        );
    }

    const identifier = (await usernameInput.inputValue()).trim();
    let password = "";
    if (await secret.isVisible().catch(() => false)) {
        password = (await secret.innerText()).trim();
        await page.context().grantPermissions(["clipboard-read", "clipboard-write"]);
        const copyButton = page.locator("main button[aria-label]").first();
        await expect(copyButton, "first-run credential copy affordance").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await copyButton.click();
        await expect(
            page
                .getByRole("status")
                .filter({ hasText: /已复制|Copied/ })
                .first(),
            "copy action must report success",
        ).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    } else {
        password = (process.env.XIHE_E2E_FIRST_RUN_PASSWORD ?? "").trim();
        if (!password) {
            throw new Error(
                "operator-provided first-run credential is not shown in the page; " +
                    "set XIHE_E2E_FIRST_RUN_PASSWORD to the deployment-provided password",
            );
        }
    }
    expect(identifier, "first-run username must be disclosed").not.toBe("");
    expect(password.length, "first-run password must be 8..128 characters").toBeGreaterThanOrEqual(
        8,
    );
    expect(password.length).toBeLessThanOrEqual(128);

    const acknowledgeResponse = page.waitForResponse(
        (response) =>
            response.request().method() === "POST" &&
            new URL(response.url()).pathname === "/api/v1/bootstrap/first-run-account/acknowledge",
    );
    await page.getByRole("button", { name: /返回登录|Return to sign in/ }).click();
    const acknowledged = await acknowledgeResponse;
    await ledger.record("first-run-acknowledge", acknowledged);
    expect(acknowledged.status(), ledger.describe("first-run-acknowledge")).toBe(200);
    // task-1940: the entry guard skips its own status probe after the ACK, so the
    // post-ACK state must be observed here. Use 127.0.0.1, not localhost: ::1 does
    // not satisfy FirstRunLocalAccess.isLoopbackAddress's numeric-literal check.
    const postAckStatusUrl = `http://127.0.0.1:${process.env.XIHE_CP_PORT}/api/v1/bootstrap/first-run-account/status`;
    const postAckStatus = await request.get(postAckStatusUrl, { timeout: LONG_TIMEOUT_MS });
    const postAckBody = await postAckStatus.text();
    expect(postAckStatus.status(), `post-ACK first-run status: ${postAckBody}`).toBe(200);
    const postAckJson = JSON.parse(postAckBody) as { pending?: boolean };
    expect(postAckJson.pending, "post-ACK first-run status must report pending=false").toBe(false);
    const ackPayload = {
        url: postAckStatusUrl,
        status: postAckStatus.status(),
        body: postAckJson,
    };
    const ackJsonText = JSON.stringify(ackPayload, null, 2);
    await test.info().attach("first-run-status-after-ack.json", {
        body: Buffer.from(ackJsonText),
        contentType: "application/json",
    });
    // task-2041: the run bundle is judged from <run>/playwright-artifacts.
    // A Playwright attachment never lands there, so write the same payload to
    // the runner-owned artifact directory when one was provided.
    const artifactsDir = process.env.XIHE_MOCK_OUTPUT_DIR;
    if (artifactsDir) {
        mkdirSync(artifactsDir, { recursive: true });
        writeFileSync(join(artifactsDir, "first-run-status-after-ack.json"), ackJsonText);
    }
    await expect(page.locator("#identifier")).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    return { identifier, password };
}

export async function loginThroughFirstRunForm(
    page: Page,
    credentials: FirstRunCredentials,
    ledger: GoldPathLedger,
): Promise<GoldPathAccount> {
    await expect(page.locator("#identifier")).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await page.locator("#identifier").fill(credentials.identifier);
    await page.locator("#password").fill(credentials.password);

    const loginResponse = page.waitForResponse(
        (response) =>
            response.request().method() === "POST" &&
            new URL(response.url()).pathname === "/api/v1/auth/login",
    );
    await page.locator('form button[type="submit"]').click();
    const response = await loginResponse;
    await ledger.record("login", response, { includeBody: false });
    expect(response.status(), ledger.describe("login")).toBe(200);
    const body = (await response.json()) as {
        accessToken?: string;
        user?: { id?: string };
    };
    expect(body.accessToken, "login must issue an access token").toBeTruthy();
    expect(body.user?.id, "login must return the user id").toBeTruthy();

    await expect(
        page.locator("#first-run-provider-key"),
        "login must continue into the first-run provider wizard",
    ).toBeVisible({ timeout: LONG_TIMEOUT_MS * 2 });
    return {
        email: credentials.identifier,
        password: credentials.password,
        accessToken: body.accessToken!,
        userId: body.user!.id!,
    };
}

export async function waitForFirstRunSeed(
    request: APIRequestContext,
    account: GoldPathAccount,
    trace: FirstInstallTrace,
): Promise<FirstRunSeedStatus> {
    let lastObservation = "not-read";
    await expect
        .poll(
            async () => {
                const response = await request.get(`${GOLDPATH_CP_URL}/api/v1/auth/seed-status`, {
                    headers: goldPathHeaders(account),
                });
                trace.noteHttp("seed-status", "GET", "/api/v1/auth/seed-status", response.status());
                if (!response.ok()) {
                    lastObservation = `HTTP ${response.status()} ${await response.text()}`;
                    return false;
                }
                const status = (await response.json()) as FirstRunSeedStatus;
                trace.seedStatus = status;
                const groups = FIRST_RUN_SEED_GROUPS.map((name) => ({
                    name,
                    status: status.groups?.[name]?.status ?? "missing",
                    lastError: status.groups?.[name]?.lastError ?? null,
                }));
                lastObservation = JSON.stringify({
                    initialized: status.initialized,
                    pending: status.pending,
                    groups,
                    warnings: status.warnings,
                });
                // `pending=false` means every group reached a terminal state (complete or skipped).
                // The spec still requires `complete` per group so a skipped group cannot masquerade
                // as a healthy first install; polling on terminal state keeps that failure fast.
                return status.initialized === true && status.pending === false;
            },
            {
                timeout: REAL_PROVIDER_POLL_MS.snapshot,
                intervals: [250, 500, 1_000, 2_000],
                message: `first-run seed did not reach six complete groups; last=${lastObservation}`,
            },
        )
        .toBe(true);

    return trace.seedStatus!;
}

export async function completeFirstRunProviderWizard(
    page: Page,
    apiKey: string,
    ledger: GoldPathLedger,
    options: FirstRunProviderOptions = {},
): Promise<void> {
    const keyInput = page.locator("#first-run-provider-key");
    await expect(keyInput).toBeVisible({ timeout: LONG_TIMEOUT_MS * 2 });
    await keyInput.fill(apiKey);

    const verifyResponse = page.waitForResponse(
        (response) =>
            response.request().method() === "POST" &&
            /^\/api\/v1\/provider-connections\/[^/]+\/verify$/.test(
                new URL(response.url()).pathname,
            ),
    );
    await page.locator('form button[type="submit"]').click();
    const verified = await verifyResponse;
    await ledger.record("provider-verify", verified);
    expect(verified.status(), ledger.describe("provider-verify")).toBe(200);

    const success = page.getByText(
        /配置完成，默认模型为\s+deepseek-flash|Setup complete\. The default model is deepseek-flash/,
    );
    const refusal = page.locator('main [role="alert"]');
    await expect(
        success.or(refusal),
        "provider wizard must select deepseek-flash and write the default profile",
    ).toBeVisible({ timeout: REAL_PROVIDER_POLL_MS.terminalRun });
    if ((await refusal.count()) > 0) {
        throw new Error(
            `provider wizard refused the DeepSeek key: ${(await refusal.first().innerText()).trim()}`,
        );
    }

    await options.beforeFinish?.();
    await page.getByRole("button", { name: /进入工作区|Enter the workspace/ }).click();
}

/**
 * Installs the managed Node runtime and adds the default-enabled Playwright entry
 * from the same wizard surface a first-run user sees.
 */
export async function installPlaywrightMcpFromOnboarding(
    page: Page,
    ledger: GoldPathLedger,
    onBeforeConfirm?: (measurement: OnboardingLayoutMeasurement) => Promise<void> | void,
): Promise<void> {
    await page.getByTestId("onboarding-mcp-recommendations-toggle").click();
    const entry = page.getByTestId("instance-mcp-catalog-entry-playwright");
    await expect(entry).toBeVisible({ timeout: LONG_TIMEOUT_MS * 2 });
    await expect(page.getByTestId("onboarding-mcp-recommendations")).toBeVisible();
    const catalogLayout = await measureOnboardingLayout(page, { groups: true });
    expect(
        catalogLayout.groupCount,
        "the compact catalog must expose grouped sections",
    ).toBeGreaterThan(0);

    const runtimeBlockerInstall = page.getByTestId("instance-mcp-catalog-runtime-blocker-install");
    const runtimeInstall = entry.getByTestId("instance-mcp-catalog-install-runtime-playwright");
    const runtimeReady = page.getByTestId("onboarding-mcp-runtime-ready");
    const runtimeNeeded =
        (await runtimeReady.count()) === 0 &&
        ((await runtimeBlockerInstall.count()) > 0 || (await runtimeInstall.count()) > 0);
    if (runtimeNeeded) {
        await expect(
            runtimeInstall,
            "the catalog asked for Node.js; the install action must be actionable",
        ).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await runtimeInstall.click();
        await expect(page.getByTestId("onboarding-mcp-runtime-confirm")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await expect(page.getByTestId("onboarding-mcp-runtime-confirm")).toHaveAttribute(
            "data-dialog-width",
            "config",
        );
        const measurement = await measureOnboardingLayout(page, {
            dialog: true,
            groups: true,
        });
        if (measurement.viewport.width >= 768) {
            expect(
                measurement.dialog?.width ?? 0,
                "runtime dialog must not fall back to the 384px confirm tier",
            ).toBeGreaterThanOrEqual(512);
        }
        if (measurement.viewport.width >= 1440) {
            expect(
                measurement.shell.width,
                "the provider wizard must not collapse below a third of a wide viewport",
            ).toBeGreaterThanOrEqual(1024);
        }
        await onBeforeConfirm?.(measurement);
        await expect(page.getByTestId("onboarding-mcp-runtime-enable")).toHaveAttribute(
            "data-state",
            "checked",
        );

        const runtimeResponsePromise = page.waitForResponse(
            (response) =>
                response.request().method() === "POST" &&
                new URL(response.url()).pathname === "/api/v1/instance/mcp/runtimes/node/install",
            { timeout: REAL_PROVIDER_POLL_MS.runtimeInstall },
        );
        await page.getByTestId("onboarding-mcp-runtime-confirm-install").click();

        const runtimeResponse = await runtimeResponsePromise;
        await ledger.record("managed-node-install", runtimeResponse);
        expect(runtimeResponse.status(), ledger.describe("managed-node-install")).toBe(200);
        // The catalog add starts only after the synchronous runtime install returns.
        // Arm its timer after that response; arming it alongside the install makes a
        // slow runtime download consume the provider terminal-run window.
        const addResponsePromise = page.waitForResponse(
            (response) =>
                response.request().method() === "POST" &&
                new URL(response.url()).pathname === "/api/v1/instance/mcp/catalog/playwright/add",
            { timeout: REAL_PROVIDER_POLL_MS.terminalRun },
        );
        const addResponse = await addResponsePromise;
        await ledger.record("playwright-catalog-add", addResponse);
        expect([200, 201], ledger.describe("playwright-catalog-add")).toContain(
            addResponse.status(),
        );
        await expect(page.getByTestId("onboarding-mcp-runtime-success")).toBeVisible({
            timeout: REAL_PROVIDER_POLL_MS.terminalRun,
        });
        return;
    }

    await entry.getByTestId("instance-mcp-catalog-add-playwright").click();
    await expect(page.getByTestId("instance-mcp-catalog-confirm")).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
    await expect(page.getByTestId("instance-mcp-catalog-enable")).toHaveAttribute(
        "data-state",
        "checked",
    );
    const addResponsePromise = page.waitForResponse(
        (response) =>
            response.request().method() === "POST" &&
            new URL(response.url()).pathname === "/api/v1/instance/mcp/catalog/playwright/add",
        { timeout: REAL_PROVIDER_POLL_MS.terminalRun },
    );
    await page.getByTestId("instance-mcp-catalog-confirm-add").click();
    const addResponse = await addResponsePromise;
    await ledger.record("playwright-catalog-add", addResponse);
    expect([200, 201], ledger.describe("playwright-catalog-add")).toContain(addResponse.status());
}

/** Proves the added entry is enabled and reachable through the CP MCP proxy. */
export async function exercisePlaywrightMcp(
    request: APIRequestContext,
    account: GoldPathAccount,
    workspaceId: string,
): Promise<void> {
    const serversResponse = await request.get(`${GOLDPATH_CP_URL}/api/v1/instance/mcp`, {
        headers: goldPathHeaders(account),
        timeout: LONG_TIMEOUT_MS,
    });
    const serversText = await serversResponse.text();
    expect(serversResponse.status(), `instance MCP readback: ${serversText}`).toBe(200);
    const payload = JSON.parse(serversText) as {
        servers?: Array<{
            name?: string;
            enabled?: boolean;
            catalogId?: string;
            packageId?: string | null;
            packageVersion?: string | null;
        }>;
    };
    const playwright = (payload.servers ?? []).find((server) => server.catalogId === "playwright");
    expect(playwright, "Playwright must be present in the instance MCP registry").toBeTruthy();
    expect(playwright?.enabled, "Playwright must reflect the confirmed opt-in").toBe(true);

    const headers = {
        Authorization: `Bearer ${account.accessToken}`,
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
        "MCP-Protocol-Version": "2026-07-28",
        "X-Workspace-Id": workspaceId,
    };
    const endpoint = `${GOLDPATH_CP_URL}/api/v1/mcp`;
    const initialize = await request.post(endpoint, {
        headers,
        timeout: LONG_TIMEOUT_MS,
        data: {
            jsonrpc: "2.0",
            method: "initialize",
            id: 1,
            params: {
                protocolVersion: "2026-07-28",
                capabilities: {},
                clientInfo: { name: "xh-first-install", version: "1" },
            },
        },
    });
    const initializeText = await initialize.text();
    expect(initialize.status(), `MCP initialize: ${initializeText}`).toBe(200);
    const sessionId = initialize.headers()["mcp-session-id"];
    const sessionHeaders = sessionId ? { ...headers, "mcp-session-id": sessionId } : headers;
    if (sessionId) {
        await request.post(endpoint, {
            headers: sessionHeaders,
            data: { jsonrpc: "2.0", method: "notifications/initialized" },
        });
    }

    const list = await request.post(endpoint, {
        headers: sessionHeaders,
        timeout: LONG_TIMEOUT_MS,
        data: { jsonrpc: "2.0", method: "tools/list", id: 2, params: {} },
    });
    const listText = await list.text();
    expect(list.status(), `playwright tools/list: ${listText}`).toBe(200);
    expect(listText, `Playwright tools missing from tools/list: ${listText}`).toContain(
        "playwright__browser_navigate",
    );

    const call = await request.post(endpoint, {
        headers: sessionHeaders,
        timeout: REAL_PROVIDER_POLL_MS.terminalRun,
        data: {
            jsonrpc: "2.0",
            method: "tools/call",
            id: 3,
            params: {
                name: "playwright__browser_navigate",
                arguments: { url: "about:blank" },
            },
        },
    });
    const callText = await call.text();
    // The logical MCP entry is installable and discoverable through the user token, but a direct
    // user tools/call is outside the frozen UI file-tool allowlist (spec/protocol/mcp.md §3.2).
    // Keep that security boundary asserted here; Agent-mediated runs use the internal path.
    expect(call.status(), `playwright tools/call: ${callText}`).toBe(403);
    expect(callText, `playwright tools/call boundary: ${callText}`).toContain(
        "Tool execution is not permitted",
    );
}

export async function createDefaultAgentSessionThroughUi(
    page: Page,
    workspaceId: string,
    ledger: GoldPathLedger,
): Promise<string> {
    const selector = page.getByTestId("workspace-agent-principal-select");
    // Current IA: the workspace root is the overview, where the primary CTA opens the seeded
    // default Agent's session without the manual picker.
    const create = page.getByTestId("workspace-overview-open-sessions");
    await expect(create).toBeVisible({ timeout: LONG_TIMEOUT_MS * 2 });
    await expect(
        selector,
        "a seeded default Agent must create the session without opening the manual picker",
    ).toHaveCount(0);

    const createResponse = page.waitForResponse((response) =>
        isSessionCreateRequest(response.url(), response.request().method()),
    );
    await create.click();
    const response = await createResponse;
    await ledger.record("create-default-session", response);
    expect(response.status(), ledger.describe("create-default-session")).toBe(201);
    const body = (await response.json()) as { id?: string; sessionId?: string };
    const sessionId = body.id ?? body.sessionId ?? "";
    expect(sessionId, "session creation must return an id").toMatch(/^[0-9a-f-]{36}$/i);

    await expect(page).toHaveURL(new RegExp(`/workbench/${workspaceId}/session/${sessionId}`), {
        timeout: LONG_TIMEOUT_MS,
    });
    await expect(page.getByTestId("chat-input")).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await expect(selector).toHaveCount(0);
    return sessionId;
}

export async function waitForSseConnected(trace: FirstInstallTrace): Promise<void> {
    await expect
        .poll(() => trace.sseStatus, {
            timeout: REAL_PROVIDER_POLL_MS.snapshot,
            intervals: [100, 250, 500],
            message: "session event stream must be connected before creating an Agent run",
        })
        .toBe(200);
}

export async function addressParticipant(
    page: Page,
    participantId: string,
    displayName: string,
): Promise<void> {
    const input = page.getByTestId("to-targets-input");
    await expect(input).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await input.fill(displayName);
    const option = page
        .locator('[data-testid="to-targets-option"]')
        .filter({ hasText: displayName })
        .first();
    await expect(option, `TO candidate ${displayName} must be present`).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
    const resolvedParticipantId =
        (await option.getAttribute("data-participant-id")) ?? participantId;
    await option.click();
    await expect(
        page.locator(
            `[data-testid="to-targets-chip"][data-participant-id="${resolvedParticipantId}"]`,
        ),
    ).toBeVisible({ timeout: LONG_TIMEOUT_MS });
}

/** Names an existing default TO chip so the test can prove it belongs to the expected Agent. */
export async function expectSingleToChip(
    page: Page,
    participantId: string,
    displayName: string,
): Promise<void> {
    await expect(page.getByTestId("to-targets-chip")).toHaveCount(1, {
        timeout: LONG_TIMEOUT_MS,
    });
    const chip = page.locator(
        `[data-testid="to-targets-chip"][data-participant-id="${participantId}"]`,
    );
    await expect(chip).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await expect(chip).toContainText(displayName);
}

/**
 * task-2197: an untouched composer omits `toParticipantIds` so CP applies the stored default TO.
 * Removing every chip is the explicit clear (`[]`), which keeps its D-1273 message-only meaning.
 */
export async function clearToTargets(page: Page): Promise<void> {
    const remove = page.getByTestId("to-targets-chip-remove");
    for (let attempt = 0; attempt < 20 && (await remove.count()) > 0; attempt += 1) {
        await remove.first().click();
    }
    await expect(page.getByTestId("to-targets-chip")).toHaveCount(0, {
        timeout: LONG_TIMEOUT_MS,
    });
}

export async function sendChatMessage(
    page: Page,
    text: string,
    ledger: GoldPathLedger,
    step = "chat",
): Promise<{
    response: Response;
    body: ChatMessageWire;
    requestBody: Record<string, unknown>;
}> {
    const input = page.getByTestId("chat-input");
    await expect(input).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await input.fill(text);
    const send = page.getByTestId("chat-send-button");
    await expect(send).toBeEnabled({ timeout: LONG_TIMEOUT_MS });

    const chatRequest = page.waitForRequest(
        (request) =>
            request.method() === "POST" && new URL(request.url()).pathname === "/api/v1/chat",
    );
    const chatResponse = page.waitForResponse(
        (response) =>
            response.request().method() === "POST" &&
            new URL(response.url()).pathname === "/api/v1/chat",
    );
    await send.click();
    const [request, response] = await Promise.all([chatRequest, chatResponse]);
    await ledger.record(step, response);
    const body = (await response.json()) as ChatMessageWire;
    let requestBody: Record<string, unknown> = {};
    try {
        requestBody = (request.postDataJSON() as Record<string, unknown> | null) ?? {};
    } catch {
        requestBody = {};
    }
    return { response, body, requestBody };
}

export async function expectUserMessageText(page: Page, text: string): Promise<void> {
    await expect
        .poll(
            () =>
                page
                    .locator('[data-slot="message"][data-align="end"]')
                    .filter({ hasText: text })
                    .count(),
            {
                timeout: LONG_TIMEOUT_MS,
                intervals: [100, 250, 500],
                message: "sent message must be visible in the conversation",
            },
        )
        .toBeGreaterThan(0);
}
