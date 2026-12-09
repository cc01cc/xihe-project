import {
    expect,
    test,
    type APIRequestContext,
    type Page,
    type Response,
    type TestInfo,
} from "@playwright/test";
import { EXPECT_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../../timeouts";
import fs from "node:fs";
import path from "node:path";
import { generateE2EPassword } from "./password";
import {
    chooseWorkspacePrincipalById,
    isSessionCreateRequest,
    openAgentSessionSelector,
} from "./agent-principal";

export const GOLDPATH_CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;

const MAX_SUMMARY_CHARS = 600;
const SENSITIVE_KEY = /access.?token|refresh.?token|password|secret|api.?key|authorization/i;

export type GoldPathAccount = {
    email: string;
    password: string;
    accessToken: string;
    userId: string;
};

type ResponseRecord = {
    step: string;
    method: string;
    path: string;
    status: number;
    body: string;
};

function redact(value: unknown): unknown {
    if (Array.isArray(value)) return value.map(redact);
    if (!value || typeof value !== "object") return value;
    return Object.fromEntries(
        Object.entries(value).map(([key, entry]) => [
            key,
            SENSITIVE_KEY.test(key) ? "[REDACTED]" : redact(entry),
        ]),
    );
}

function summarizeBody(raw: string): string {
    if (!raw) return "";
    try {
        return JSON.stringify(redact(JSON.parse(raw))).slice(0, MAX_SUMMARY_CHARS);
    } catch {
        return raw
            .replace(
                /(accessToken|refreshToken|password|apiKey)"?\s*:\s*"[^"]*"/gi,
                "$1=[REDACTED]",
            )
            .replace(/\s+/g, " ")
            .slice(0, MAX_SUMMARY_CHARS);
    }
}

export class GoldPathLedger {
    private readonly records: ResponseRecord[] = [];

    async record(
        step: string,
        response: Response,
        options: { includeBody?: boolean } = {},
    ): Promise<void> {
        const request = response.request();
        const path = new URL(response.url()).pathname;
        let body = "";
        if (options.includeBody !== false) {
            try {
                body = summarizeBody(await response.text());
            } catch (cause) {
                body = `body unavailable: ${cause instanceof Error ? cause.message : String(cause)}`;
            }
        }
        this.records.push({
            step,
            method: request.method(),
            path,
            status: response.status(),
            body,
        });
        if (this.records.length > 20) this.records.shift();
    }

    describe(step: string): string {
        const last = this.records.at(-1);
        if (!last) return `${step}; no HTTP response recorded yet`;
        return [
            step,
            `last=${last.status} ${last.method} ${last.path}`,
            last.body ? `body=${last.body}` : "",
        ]
            .filter(Boolean)
            .join("; ");
    }

    async attachOnFailure(testInfo: TestInfo, page: Page, cause: unknown): Promise<void> {
        const payload = {
            url: page.url(),
            failure: summarizeBody(cause instanceof Error ? cause.message : String(cause)),
            responses: this.records,
        };
        await testInfo.attach("goldpath-failure-summary.json", {
            body: JSON.stringify(payload, null, 2),
            contentType: "application/json",
        });
    }
}

export async function registerGoldPathAccount(
    request: APIRequestContext,
    tag: string,
): Promise<GoldPathAccount> {
    const password = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();
    const email = `${tag}-${Date.now()}-${Math.random().toString(36).slice(2, 8)}@test.local`;
    const response = await request.post(`${GOLDPATH_CP_URL}/api/v1/auth/register`, {
        data: { email, password, name: `GoldPath ${tag}` },
    });
    const body = await response.text();
    expect([200, 201], `register ${response.status()}: ${body}`).toContain(response.status());
    const payload = JSON.parse(body) as {
        accessToken?: string;
        user?: { id?: string };
    };
    expect(payload.accessToken, "register must issue an access token").toBeTruthy();
    expect(payload.user?.id, "register must return the user id").toBeTruthy();
    return {
        email,
        password,
        accessToken: payload.accessToken!,
        userId: payload.user!.id!,
    };
}

export function goldPathHeaders(account: GoldPathAccount, workspaceId?: string) {
    return {
        Authorization: `Bearer ${account.accessToken}`,
        "Content-Type": "application/json",
        ...(workspaceId ? { "X-Workspace-Id": workspaceId } : {}),
    };
}

export async function loginThroughForm(
    page: Page,
    account: GoldPathAccount,
    ledger: GoldPathLedger,
): Promise<void> {
    await page.goto("/login", { waitUntil: "load" });
    await expect(page.locator("#identifier")).toBeVisible({ timeout: EXPECT_TIMEOUT_MS });
    await page.locator("#identifier").fill(account.email);
    await page.locator("#password").fill(account.password);

    const loginResponse = page.waitForResponse(
        (response) =>
            response.url().endsWith("/api/v1/auth/login") && response.request().method() === "POST",
    );
    await page.locator('form button[type="submit"]').click();
    const response = await loginResponse;
    await ledger.record("login", response, { includeBody: false });
    expect(response.status(), ledger.describe("login")).toBe(200);

    await page.waitForURL(/\/workbench(?:\/|$)/, { timeout: LONG_TIMEOUT_MS });
    await expect(page.locator("#identifier")).toHaveCount(0);
}

export async function enterPreparedWorkbench(page: Page, workspaceId: string): Promise<void> {
    await page.goto("/workbench", { waitUntil: "load" });
    const pickerItem = page.getByTestId(`workspace-picker-item-${workspaceId}`);
    const targetPath = `/workbench/${workspaceId}`;
    let landing = "";
    await expect
        .poll(
            async () => {
                if (new URL(page.url()).pathname.startsWith(targetPath)) {
                    landing = "entered";
                } else if (await pickerItem.isVisible().catch(() => false)) {
                    landing = "picker";
                }
                return landing;
            },
            {
                timeout: LONG_TIMEOUT_MS,
                intervals: [250, 500],
                message: `workspace ${workspaceId} must be reachable from the /workbench picker`,
            },
        )
        .not.toBe("");
    if (landing === "picker") await pickerItem.click();

    await page.waitForURL(new RegExp(`/workbench/${workspaceId}(?:/|$)`), {
        timeout: LONG_TIMEOUT_MS,
    });
    const pathname = new URL(page.url()).pathname;
    if (pathname.startsWith(targetPath) && pathname.slice(targetPath.length) !== "") {
        await expect(page.getByTestId("workspace-conversation")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        return;
    }
    // `/workbench/:workspaceId` is the workspace overview (工作台 > 工作区 > 会话). It exposes
    // the recent-session index and the new-session CTA; the conversation panel only exists under
    // `/session/:sessionId`.
    await expect(
        page
            .getByTestId("workspace-overview-page")
            .or(page.getByTestId("workspace-recent-sessions"))
            .first(),
    ).toBeVisible({ timeout: LONG_TIMEOUT_MS });
}

export async function createSessionThroughUi(
    page: Page,
    workspaceId: string,
    principalId: string,
    ledger: GoldPathLedger,
    account: GoldPathAccount,
): Promise<string> {
    const sessionCreateResponse = page.waitForResponse((response) =>
        isSessionCreateRequest(response.url(), response.request().method()),
    );
    // task-1655：会话页左栏首屏是折叠 rail，旧 `sidebar-workspace-group-new-*` 根本不渲染；
    // 概览页（`/workbench/:id`）的主 CTA 是 `workspace-overview-open-sessions`。两条现行入口
    // 的判定已由共享 helper 收口（含移动端与 `?newChat=1` 分支），这里不再维护第二份。
    //
    // task-1655 另一面：会话卡在概览页时不能点 `?newChat=1` 自己——那里没有会话，只能从
    // 概览的「新建会话」加 `newChat=1` 进会话再创建。`/workbench/:id` 首页也不暴露
    // `sidebar-new-chat*`（那是 `WorkspaceView` 的会话内入口）。
    const overview = page.getByTestId("workspace-overview-open-sessions");
    if (await overview.isVisible().catch(() => false)) {
        const newChatUrl = new URL(page.url());
        newChatUrl.searchParams.set("newChat", "1");
        await page.goto(newChatUrl.toString(), { waitUntil: "load" });
        const settle = await Promise.race([
            sessionCreateResponse.then((response) => ({
                kind: "created" as const,
                response,
            })),
            page
                .getByTestId("workspace-agent-principal-select")
                .waitFor({ state: "visible", timeout: LONG_TIMEOUT_MS })
                .then(() => ({ kind: "selector" as const })),
        ]);
        if (settle.kind === "created") {
            // `WorkspaceRootView` treats an explicit `isDefault` as the fixture's binding:
            // `?newChat=1` submits that principal directly instead of re-prompting the picker.
            await ledger.record("create-session", settle.response);
            expect(settle.response.status(), ledger.describe("create-session")).toBe(201);
            const body = (await settle.response.json()) as {
                id?: string;
                sessionId?: string;
            };
            const sessionId = body.id ?? body.sessionId ?? "";
            expect(sessionId, "session creation must return an id").toMatch(/^[0-9a-f-]{36}$/i);
            await expect(page).toHaveURL(
                new RegExp(`/workbench/${workspaceId}/session/${sessionId}`),
                { timeout: LONG_TIMEOUT_MS },
            );
            const sessionResponse = await page.request.get(
                `${GOLDPATH_CP_URL}/api/v1/sessions/${sessionId}`,
                { headers: goldPathHeaders(account, workspaceId) },
            );
            expect(
                sessionResponse.status(),
                `session readback ${sessionResponse.status()}: ${await sessionResponse.text()}`,
            ).toBe(200);
            const created = (await sessionResponse.json()) as {
                agentPrincipalId?: string;
            };
            expect(
                created.agentPrincipalId,
                "default-Agent session must bind the fixture principal",
            ).toBe(principalId);
            await expect(page.getByTestId("chat-input")).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
            return sessionId;
        }
        // 首启工作区快照的默认 Agent（Lead）指向 deepseek；空 body 打开选择器会先撞
        // PROVIDER_REQUIRED / 推理链，而本 spec 的 fake LLM 是 openai。选择器一旦先弹
        // 「没有可用的模型连接」，点「选择智能体」仍能出来——先把这张提示收起再等选择器，
        // 否则 `openAgentSessionSelector` 在提示态上干等（真栈读数：agentSelect=0）。
        const providerBlocked = page.getByRole("button", { name: "选择智能体" });
        if (await providerBlocked.isVisible().catch(() => false)) {
            await providerBlocked.click();
        }
    }
    await openAgentSessionSelector(page);
    await expect(page.getByTestId("workspace-agent-principal-select")).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
    await chooseWorkspacePrincipalById(
        page,
        page.getByTestId("workspace-agent-principal-select"),
        principalId,
    );

    const createResponse = page.waitForResponse((response) =>
        isSessionCreateRequest(response.url(), response.request().method()),
    );
    await page.getByTestId("workspace-create-agent-session").click();
    const response = await createResponse;
    await ledger.record("create-session", response);
    expect(response.status(), ledger.describe("create-session")).toBe(201);
    const body = (await response.json()) as { id?: string; sessionId?: string };
    const sessionId = body.id ?? body.sessionId ?? "";
    expect(sessionId, "session creation must return an id").toMatch(/^[0-9a-f-]{36}$/i);
    await expect(page).toHaveURL(new RegExp(`/workbench/${workspaceId}/session/${sessionId}`), {
        timeout: LONG_TIMEOUT_MS,
    });
    await expect(page.getByTestId("chat-input")).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    return sessionId;
}

export async function sendFirstMessage(
    page: Page,
    text: string,
    ledger: GoldPathLedger,
    sessionId: string,
    account: GoldPathAccount,
    workspaceId: string,
): Promise<string> {
    const input = page.getByTestId("chat-input");
    await expect(input).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    // CP treats an omitted TO as an ordinary conversation message (`message_only`, no Run).
    // This spec asserts the assistant reply, so target the session's PRIMARY Agent explicitly.
    const roster = await page.request.get(
        `${GOLDPATH_CP_URL}/api/v1/sessions/${sessionId}/participants`,
        { headers: goldPathHeaders(account, workspaceId) },
    );
    expect(
        roster.status(),
        `participants readback ${roster.status()}: ${await roster.text()}`,
    ).toBe(200);
    const rosterBody = (await roster.json()) as {
        participants?: Array<{
            displayName?: string;
            role?: string;
            principalKind?: string;
        }>;
    };
    const primaryAgent = (rosterBody.participants ?? []).find(
        (item) => item.role === "PRIMARY" && item.principalKind === "AGENT",
    );
    expect(primaryAgent?.displayName, "session must expose its PRIMARY Agent name").toBeTruthy();
    const to = page.getByTestId("to-targets-input");
    await expect(to, "the composer must expose its TO recipient field").toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
    await to.fill(primaryAgent!.displayName!);
    await to.press("Enter");
    await expect(
        page.getByTestId("to-targets-chip").filter({ hasText: primaryAgent!.displayName! }),
    ).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await input.fill(text);
    const send = page.getByTestId("chat-send-button");
    await expect(send).toBeEnabled({ timeout: EXPECT_TIMEOUT_MS });

    const chatResponse = page.waitForResponse(
        (response) =>
            response.url().endsWith("/api/v1/chat") && response.request().method() === "POST",
    );
    await send.click();
    const response = await chatResponse;
    await ledger.record("first-message", response);
    expect([200, 202], ledger.describe("first-message")).toContain(response.status());
    const body = (await response.json()) as { runId?: string };
    expect(body.runId, "chat submit must return a runId").toMatch(/^[0-9a-f-]{36}$/i);
    return body.runId!;
}

export async function expectAssistantReply(
    page: Page,
    timeoutMs: number = LONG_TIMEOUT_MS,
): Promise<string> {
    const assistant = page.locator('[data-slot="message"][data-align="start"]').last();
    const viewport = page.getByTestId("message-scroller-viewport");
    let visibilityReadout:
        | {
              hasText: boolean;
              assistantRect: Awaited<ReturnType<typeof assistant.boundingBox>>;
              viewportRect: Awaited<ReturnType<typeof viewport.boundingBox>>;
              scrollTop: number | null;
              scrollHeight: number | null;
              intersectionHeight: number;
              intersects: boolean;
          }
        | undefined;

    async function readVisibility() {
        const [text, assistantRect, viewportRect, scrollMetrics] = await Promise.all([
            assistant.innerText().catch(() => ""),
            assistant.boundingBox().catch(() => null),
            viewport.boundingBox().catch(() => null),
            viewport
                .evaluate((element) => ({
                    scrollTop: element.scrollTop,
                    scrollHeight: element.scrollHeight,
                }))
                .catch(() => null),
        ]);
        const intersectionHeight =
            assistantRect && viewportRect
                ? Math.max(
                      0,
                      Math.min(
                          assistantRect.y + assistantRect.height,
                          viewportRect.y + viewportRect.height,
                      ) - Math.max(assistantRect.y, viewportRect.y),
                  )
                : 0;

        return {
            hasText: Boolean(text.trim()),
            assistantRect,
            viewportRect,
            scrollTop: scrollMetrics?.scrollTop ?? null,
            scrollHeight: scrollMetrics?.scrollHeight ?? null,
            intersectionHeight,
            intersects: intersectionHeight > 0,
        };
    }

    try {
        await expect
            .poll(
                async () => {
                    visibilityReadout = await readVisibility();
                    return visibilityReadout;
                },
                {
                    timeout: timeoutMs,
                    intervals: [500, 1_000],
                    message:
                        "assistant first reply must render non-empty text and intersect the message viewport",
                },
            )
            .toMatchObject({ hasText: true, intersects: true });
        await expect(page.getByTestId("message-error")).toHaveCount(0);
    } finally {
        visibilityReadout ??= await readVisibility();
        const captureId = test.info().attachments.length + 1;

        const visibilityJson = Buffer.from(JSON.stringify(visibilityReadout, null, 2));
        const outputDir = process.env.XIHE_MOCK_OUTPUT_DIR?.trim();
        if (outputDir) {
            fs.mkdirSync(outputDir, { recursive: true });
            fs.writeFileSync(
                path.join(outputDir, `assistant-reply-visibility-${captureId}.json`),
                visibilityJson,
            );
        }
        await test.info().attach(`assistant-reply-visibility-${captureId}.json`, {
            body: visibilityJson,
            contentType: "application/json",
        });
        await test.info().attach(`assistant-reply-visibility-${captureId}.png`, {
            body: await page.screenshot({ type: "png", scale: "css" }),
            contentType: "image/png",
        });
    }

    return (await assistant.innerText()).trim();
}

export async function expectReplyPersistsAfterReload(
    page: Page,
    expectedText: string,
): Promise<void> {
    await page.reload({ waitUntil: "load" });
    await expect(page.getByTestId("chat-input")).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await expect
        .poll(() => page.locator('[data-slot="message"]').count(), {
            timeout: LONG_TIMEOUT_MS,
            intervals: [500, 1_000],
            message: "reload must restore the user and assistant messages",
        })
        .toBeGreaterThanOrEqual(2);
    const assistant = page.locator('[data-slot="message"][data-align="start"]').last();
    await expect
        .poll(async () => (await assistant.innerText().catch(() => "")).trim(), {
            timeout: LONG_TIMEOUT_MS,
            intervals: [500, 1_000],
            message: "assistant reply must remain readable after reload",
        })
        .toContain(expectedText.slice(0, Math.min(48, expectedText.length)));
}

export async function waitForRunSucceeded(
    request: APIRequestContext,
    account: GoldPathAccount,
    workspaceId: string,
    runId: string,
    timeoutMs: number = LONG_TIMEOUT_MS,
): Promise<void> {
    await expect
        .poll(
            async () => {
                const response = await request.get(`${GOLDPATH_CP_URL}/api/v1/chat/runs/${runId}`, {
                    headers: goldPathHeaders(account, workspaceId),
                });
                if (!response.ok()) return `HTTP ${response.status()}`;
                const body = (await response.json()) as { status?: string };
                return body.status ?? "unknown";
            },
            {
                timeout: timeoutMs,
                intervals: [500, 1_000],
                message: `run ${runId} must reach a successful terminal state`,
            },
        )
        .toBe("succeeded");
}
