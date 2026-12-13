/**
 * 首次安装夹具的引导流程、provider 向导与 MCP 安装/演练步骤。
 *
 * <p>由 `first-install.ts` 拆分而来。
 */
import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { expect, test, type APIRequestContext, type Page, type Response } from "@playwright/test";
import { LONG_TIMEOUT_MS, REAL_PROVIDER_POLL_MS } from "../../timeouts";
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

export interface LastResponse {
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
 * the first-install journey must bind visual density to real geometry.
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
 * Failure evidence. The spec must name the step, the last HTTP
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
    // the entry guard skips its own status probe after the ACK, so the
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
    // the run bundle is judged from <run>/playwright-artifacts.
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
