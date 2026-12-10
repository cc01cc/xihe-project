// timeout-exempt: empty-packaged-install -> administrator -> DeepSeek verify -> first Agent reply is a real-provider L2 path
import { expect, test, type APIRequestContext } from "@playwright/test";
import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { LONG_TIMEOUT_MS, REAL_PROVIDER_POLL_MS } from "../timeouts";
import {
    addressParticipant,
    captureOnboardingScreenshot,
    clearToTargets,
    completeFirstRunProviderWizard,
    createDefaultAgentSessionThroughUi,
    exercisePlaywrightMcp,
    expectSingleToChip,
    expectUserMessageText,
    FIRST_RUN_SEED_GROUPS,
    FirstInstallTrace,
    installPlaywrightMcpFromOnboarding,
    loginThroughFirstRunForm,
    readFirstRunAdministrator,
    sendChatMessage,
    waitForFirstRunSeed,
    waitForSseConnected,
    measureOnboardingLayout,
} from "./helpers/first-install";
import {
    enterPreparedWorkbench,
    expectAssistantReply,
    GOLDPATH_CP_URL,
    GoldPathLedger,
    goldPathHeaders,
    waitForRunSucceeded,
    type GoldPathAccount,
} from "./helpers/goldpath";
import { waitForControlPlaneAgentReady } from "./helpers/journey";

interface WorkspaceRow {
    id?: string;
    name?: string;
}

interface WorkspaceAgentRow {
    principalId?: string;
    name?: string;
    bound?: boolean;
    disabled?: boolean;
    isDefault?: boolean;
}

interface SkillBindingRow {
    bindingId?: string;
    skillId?: string;
    name?: string;
    scopeType?: string;
}

interface ProviderConnectionRow {
    id?: string;
    providerId?: string;
    connectionKey?: string;
    scope?: string;
    operation?: string;
    status?: string;
    hasKey?: boolean;
}

interface SessionParticipantRow {
    participantId?: string;
    principalId?: string;
    principalKind?: string;
    displayName?: string;
    deliveryDefaults?: string[] | null;
    disabledAt?: string | null;
}

interface SessionRunRow {
    runId?: string;
    status?: string;
}

async function getJson<T>(
    request: APIRequestContext,
    trace: FirstInstallTrace,
    label: string,
    path: string,
    account: GoldPathAccount,
    workspaceId?: string,
): Promise<T> {
    const response = await request.get(`${GOLDPATH_CP_URL}${path}`, {
        headers: goldPathHeaders(account, workspaceId),
        timeout: LONG_TIMEOUT_MS,
    });
    trace.noteHttp(label, "GET", new URL(response.url()).pathname, response.status());
    const text = await response.text();
    expect(response.status(), `${label}: ${text}`).toBe(200);
    return JSON.parse(text) as T;
}

async function readSessionRuns(
    request: APIRequestContext,
    trace: FirstInstallTrace,
    account: GoldPathAccount,
    workspaceId: string,
    sessionId: string,
): Promise<SessionRunRow[]> {
    const body = await getJson<{ runs?: SessionRunRow[] } | SessionRunRow[]>(
        request,
        trace,
        "session-runs",
        `/api/v1/chat/sessions/${sessionId}/runs?page=0&size=50`,
        account,
        workspaceId,
    );
    return Array.isArray(body) ? body : (body.runs ?? []);
}

test.describe.configure({ mode: "serial", retries: 0 });

const FIRST_INSTALL_UI_ENABLED = process.env.XIHE_E2E_FIRST_INSTALL_UI === "1";
const FIRST_INSTALL_MCP = (process.env.XIHE_E2E_FIRST_INSTALL_MCP ?? "skip").trim();
const INSTALL_PLAYWRIGHT = FIRST_INSTALL_MCP === "playwright";
const FIRST_INSTALL_LOCALE = (process.env.XIHE_E2E_LOCALE ?? "").trim();

test.describe("@host @first-install-ui task-1691 first install — blank stack to first Lead reply", () => {
    test.skip(
        !FIRST_INSTALL_UI_ENABLED,
        "set XIHE_E2E_FIRST_INSTALL_UI=1 against an empty packaged stack with XIHE_E2E_DEEPSEEK_KEY",
    );

    test.setTimeout(REAL_PROVIDER_POLL_MS.terminalRun * (INSTALL_PLAYWRIGHT ? 4 : 3));

    test("discloses the admin credential, verifies DeepSeek, lands in one workspace, and separates default Lead, explicit Lead, and message-only sends", async ({
        page,
        request,
    }) => {
        const trace = new FirstInstallTrace();
        trace.install(page);
        const ledger = new GoldPathLedger();
        const consoleErrors: string[] = [];
        const pageErrors: string[] = [];
        const requestFailures: Array<{ url: string; method: string; failure: string }> = [];
        const failedResponses: Array<{
            url: string;
            method: string;
            status: number;
            resourceType: string;
        }> = [];
        page.on("console", (message) => {
            if (message.type() === "error") consoleErrors.push(message.text());
        });
        page.on("pageerror", (error) => pageErrors.push(error.message));
        page.on("requestfailed", (request) =>
            requestFailures.push({
                url: request.url(),
                method: request.method(),
                failure: request.failure()?.errorText ?? "unknown",
            }),
        );
        page.on("response", (response) => {
            if (response.status() < 400) return;
            const safeUrl = new URL(response.url());
            failedResponses.push({
                url: `${safeUrl.origin}${safeUrl.pathname}`,
                method: response.request().method(),
                status: response.status(),
                resourceType: response.request().resourceType(),
            });
        });
        const nonce = `${Date.now().toString(36)}${Math.random().toString(36).slice(2, 8)}`;
        if (FIRST_INSTALL_LOCALE) {
            expect(["zh-Hans", "en"]).toContain(FIRST_INSTALL_LOCALE);
            await page.addInitScript((locale) => {
                if (window.location.protocol === "http:" || window.location.protocol === "https:") {
                    window.localStorage.setItem("xihe-language", locale);
                }
            }, FIRST_INSTALL_LOCALE);
        }
        const deepseekKey = (
            process.env.XIHE_E2E_DEEPSEEK_KEY ??
            process.env.XIHE_DEEPSEEK_API_KEY ??
            ""
        ).trim();
        // The first-run page is a one-shot surface: failing later would already have consumed the
        // launcher marker. Refuse before any navigation when the real provider key is absent.
        expect(
            deepseekKey.length,
            "XIHE_E2E_DEEPSEEK_KEY (or XIHE_DEEPSEEK_API_KEY) must provide the real DeepSeek key",
        ).toBeGreaterThan(0);

        try {
            trace.enter(1, "first-run administrator credential");
            const credentials = await readFirstRunAdministrator(
                page,
                request,
                ledger,
                trace,
                FIRST_INSTALL_LOCALE || undefined,
            );
            await test.info().attach("first-run-login-empty.png", {
                body: await page.screenshot({ fullPage: true }),
                contentType: "image/png",
            });

            trace.enter(2, "login and enter the provider wizard");
            const account = await loginThroughFirstRunForm(page, credentials, ledger);
            if (FIRST_INSTALL_LOCALE) {
                await expect(page.locator("html")).toHaveAttribute("lang", FIRST_INSTALL_LOCALE);
            }

            trace.enter(3, "seed groups complete");
            const seed = await waitForFirstRunSeed(request, account, trace);
            expect(seed.initialized).toBe(true);
            expect(seed.pending).toBe(false);
            for (const group of FIRST_RUN_SEED_GROUPS) {
                expect(
                    seed.groups?.[group]?.status,
                    `seed group ${group}: ${JSON.stringify(seed.groups?.[group])}`,
                ).toBe("complete");
            }

            trace.enter(4, "default workspace");
            const workspaces = await getJson<WorkspaceRow[]>(
                request,
                trace,
                "workspaces",
                "/api/v1/workspaces",
                account,
            );
            expect(workspaces, "the first-run seed must create exactly one workspace").toHaveLength(
                1,
            );
            expect(workspaces[0]?.name).toBe("Default workspace");
            const workspaceId = workspaces[0]?.id ?? "";
            expect(workspaceId).toMatch(/^[0-9a-f-]{36}$/i);

            trace.enter(5, "default Agent and Skill");
            const agentsBody = await getJson<{ agents?: WorkspaceAgentRow[] }>(
                request,
                trace,
                "workspace-agents",
                `/api/v1/workspaces/${workspaceId}/agents`,
                account,
                workspaceId,
            );
            const agents = agentsBody.agents ?? [];
            expect(agents).toHaveLength(3);
            const defaults = agents.filter((agent) => agent.isDefault === true);
            expect(defaults, "exactly one server-projected default Agent").toHaveLength(1);
            expect(defaults[0]?.name).toBe("Lead");
            const lead = defaults[0]!;
            const leadId = lead.principalId ?? "";
            expect(leadId).toMatch(/^[0-9a-f-]{36}$/i);

            const skillsBody = await getJson<{ items?: SkillBindingRow[] }>(
                request,
                trace,
                "lead-skills",
                `/api/v1/agent-principals/${leadId}/skills`,
                account,
            );
            const leadSkills = skillsBody.items ?? [];
            for (const expected of ["create-skill", "document-organizer", "code-review"]) {
                const binding = leadSkills.find((item) => item.name === expected);
                expect(binding, `Lead must receive starter Skill ${expected}`).toBeTruthy();
                expect(
                    binding?.scopeType,
                    `starter Skill ${expected} must be an instance binding`,
                ).toBe("instance");
            }

            trace.enter(6, "DeepSeek first-run provider wizard");
            await expect(page.locator("#first-run-provider-key")).toBeVisible();
            const providerEntryLayout = await measureOnboardingLayout(page);
            await test.info().attach("provider-entry-layout.json", {
                body: JSON.stringify(providerEntryLayout, null, 2),
                contentType: "application/json",
            });
            await test.info().attach("provider-entry.png", {
                body: await captureOnboardingScreenshot(page).then((image) => image.body),
                contentType: "image/png",
            });
            await completeFirstRunProviderWizard(page, deepseekKey, ledger, {
                beforeFinish: async () => {
                    if (FIRST_INSTALL_LOCALE) {
                        await expect(page.locator("html")).toHaveAttribute(
                            "lang",
                            FIRST_INSTALL_LOCALE,
                        );
                    }
                    const onboardingLayout = await measureOnboardingLayout(page);
                    if (onboardingLayout.viewport.width >= 1440) {
                        expect(
                            onboardingLayout.shell.width,
                            "first-run must use the wide provider shell instead of a 512px column",
                        ).toBeGreaterThanOrEqual(1024);
                    }
                    await test.info().attach("onboarding-layout.json", {
                        body: JSON.stringify(onboardingLayout, null, 2),
                        contentType: "application/json",
                    });
                    await test
                        .info()
                        .attach("onboarding-layout.png", await captureOnboardingScreenshot(page));
                    if (INSTALL_PLAYWRIGHT) {
                        await installPlaywrightMcpFromOnboarding(
                            page,
                            ledger,
                            async (measurement) => {
                                await test.info().attach("onboarding-runtime-dialog-layout.json", {
                                    body: JSON.stringify(measurement, null, 2),
                                    contentType: "application/json",
                                });
                                await test
                                    .info()
                                    .attach(
                                        "onboarding-runtime-dialog-layout.png",
                                        await captureOnboardingScreenshot(page),
                                    );
                            },
                        );
                    }
                },
            });

            trace.enter(7, "provider connection, profile, and workspace landing");
            const connectionsBody = await getJson<{ connections?: ProviderConnectionRow[] }>(
                request,
                trace,
                "provider-connections",
                "/api/v1/provider-connections",
                account,
            );
            const connections = connectionsBody.connections ?? [];
            const differentScopeCopies = connections.filter(
                (connection) =>
                    connection.providerId === "deepseek" &&
                    connection.connectionKey === "default" &&
                    connection.scope !== "INSTANCE",
            );
            expect(
                differentScopeCopies,
                "the only deepseek/default row may be the seeded INSTANCE row; no USER copy",
            ).toHaveLength(0);
            const deepseekDefaults = connections.filter(
                (connection) =>
                    connection.providerId === "deepseek" &&
                    connection.connectionKey === "default" &&
                    connection.scope === "INSTANCE",
            );
            expect(
                connections.filter(
                    (connection) =>
                        connection.connectionKey === "default" && connection.scope === "INSTANCE",
                ),
                "the seed set must still contain both instance default connections after verify",
            ).toHaveLength(2);
            expect(
                connections
                    .filter(
                        (connection) =>
                            connection.status === "READY" && connection.operation === "chat",
                    )
                    .map((connection) => connection.providerId),
                "DeepSeek verify must leave exactly one READY chat connection",
            ).toEqual(["deepseek"]);
            expect(
                connections.filter(
                    (connection) =>
                        connection.providerId === "opencode-go" &&
                        connection.connectionKey === "default",
                ),
                "the unconfigured OpenCode default must still exist without blocking chat",
            ).toHaveLength(1);
            expect(
                connections.filter(
                    (connection) =>
                        connection.providerId === "opencode-go" &&
                        connection.connectionKey === "default",
                )[0]?.status,
                "OpenCode stays UNVERIFIED after the DeepSeek verify",
            ).toBe("UNVERIFIED");
            expect(deepseekDefaults, "exactly one deepseek/default connection").toHaveLength(1);
            expect(deepseekDefaults[0]?.scope).toBe("INSTANCE");
            expect(deepseekDefaults[0]?.status).toBe("READY");
            expect(deepseekDefaults[0]?.hasKey).toBe(true);
            expect(
                connections.filter(
                    (connection) =>
                        connection.providerId === "deepseek" && connection.scope === "USER",
                ),
                "the instance administrator must not create a second USER DeepSeek connection",
            ).toHaveLength(0);

            const modelConfig = await getJson<Record<string, string>>(
                request,
                trace,
                "instance-model-config",
                "/api/v1/config/model-config?layer=instance",
                account,
            );
            expect(modelConfig.profile, "instance model profile must be written").toBeTruthy();
            expect(JSON.parse(modelConfig.profile!)).toEqual({
                providerId: "deepseek",
                connectionKey: "default",
                model: "deepseek-flash",
            });

            // The wizard may land directly in the single default workspace, or on the picker when
            // the login happened before the seed finished creating it. `enterPreparedWorkbench`
            // covers both real user paths without synthesising navigation state.
            await enterPreparedWorkbench(page, workspaceId);
            await waitForControlPlaneAgentReady(
                request,
                goldPathHeaders(account, workspaceId),
                REAL_PROVIDER_POLL_MS.terminalRun,
            );

            trace.enter(8, "create a session with the default Agent");
            const sessionId = await createDefaultAgentSessionThroughUi(page, workspaceId, ledger);
            const session = await getJson<{
                agentPrincipalId?: string;
                workspaceId?: string;
            }>(
                request,
                trace,
                "session-readback",
                `/api/v1/sessions/${sessionId}`,
                account,
                workspaceId,
            );
            expect(session.agentPrincipalId).toBe(leadId);
            expect(session.workspaceId).toBe(workspaceId);

            const roster = await getJson<{ participants?: SessionParticipantRow[] }>(
                request,
                trace,
                "session-participants",
                `/api/v1/sessions/${sessionId}/participants`,
                account,
                workspaceId,
            );
            const defaultTo = (roster.participants ?? []).filter(
                (participant) =>
                    participant.principalKind === "AGENT" &&
                    !participant.disabledAt &&
                    (participant.deliveryDefaults ?? []).includes("to"),
            );
            expect(defaultTo, "the seeded default Agent must be the one default TO").toHaveLength(
                1,
            );
            expect(defaultTo[0]?.principalId, "default TO must resolve to Lead").toBe(leadId);
            const defaultToParticipantId = defaultTo[0]?.participantId ?? "";
            expect(defaultToParticipantId).toMatch(/^[0-9a-f-]{36}$/i);
            await expectSingleToChip(page, defaultToParticipantId, "Lead");

            // The composer must have an event stream before the first send; a 202 Run submission
            // does not start without it.
            await waitForSseConnected(trace);

            trace.enter(9, "message without explicit TO uses the default Lead");
            const ordinaryText = `task-1691 ordinary ${nonce}`;
            const ordinary = await sendChatMessage(page, ordinaryText, ledger, "ordinary-message");
            expect(ordinary.response.status(), ledger.describe("ordinary-message")).toBe(202);
            expect(
                ordinary.requestBody,
                "an untouched composer must omit toParticipantIds so CP applies the default TO",
            ).not.toHaveProperty("toParticipantIds");
            expect(ordinary.body.status).not.toBe("message_only");
            expect(ordinary.body.messageId).toMatch(/^[0-9a-f-]{36}$/i);
            expect(ordinary.body.runId, "the default TO must create a Lead Run").toMatch(
                /^[0-9a-f-]{36}$/i,
            );
            expect(ordinary.body.agentPrincipalId, "default TO Run belongs to Lead").toBe(leadId);
            await expectUserMessageText(page, ordinaryText);
            await expect(page.getByTestId("provider-binding-guide-body")).toHaveCount(0);
            await waitForRunSucceeded(
                request,
                account,
                workspaceId,
                ordinary.body.runId!,
                REAL_PROVIDER_POLL_MS.terminalRun,
            );
            const ordinaryReply = await expectAssistantReply(page, REAL_PROVIDER_POLL_MS.sseWindow);
            expect(ordinaryReply, "default Lead reply must not be blank").toMatch(/\S/);
            const runsAfterDefault = await readSessionRuns(
                request,
                trace,
                account,
                workspaceId,
                sessionId,
            );
            expect(runsAfterDefault, "the default TO turn creates exactly one Run").toHaveLength(1);

            trace.enter(10, "message explicitly addressed to Lead");
            await clearToTargets(page);
            await addressParticipant(page, defaultToParticipantId, "Lead");
            await expectSingleToChip(page, defaultToParticipantId, "Lead");
            const leadText = `task-1691 To Lead ${nonce}: reply with one short confirmation.`;
            const targeted = await sendChatMessage(page, leadText, ledger, "lead-message");
            expect(targeted.requestBody.toParticipantIds).toEqual([defaultToParticipantId]);
            expect([200, 202], ledger.describe("lead-message")).toContain(
                targeted.response.status(),
            );
            expect(targeted.body.runId, "To Lead must create an Agent Run").toMatch(
                /^[0-9a-f-]{36}$/i,
            );
            expect(targeted.body.agentPrincipalId, "explicit Lead TO belongs to Lead").toBe(leadId);
            await expectUserMessageText(page, leadText);
            await waitForRunSucceeded(
                request,
                account,
                workspaceId,
                targeted.body.runId!,
                REAL_PROVIDER_POLL_MS.terminalRun,
            );
            const reply = await expectAssistantReply(page, REAL_PROVIDER_POLL_MS.sseWindow);
            expect(reply, "Lead reply must not be blank").toMatch(/\S/);
            await expect(page.getByTestId("message-error")).toHaveCount(0);
            const runsAfterTargeted = await readSessionRuns(
                request,
                trace,
                account,
                workspaceId,
                sessionId,
            );
            expect(runsAfterTargeted, "the explicit Lead turn creates a second Run").toHaveLength(
                2,
            );
            const replyShot = await page.screenshot({ fullPage: true });
            const shotDir = process.env.XIHE_E2E_FIRST_INSTALL_SHOTS?.trim();
            if (shotDir) {
                mkdirSync(shotDir, { recursive: true });
                writeFileSync(
                    join(shotDir, `first-lead-reply-${FIRST_INSTALL_LOCALE || "default"}.png`),
                    replyShot,
                );
            }
            await test.info().attach("first-lead-reply.png", {
                body: replyShot,
                contentType: "image/png",
            });

            trace.enter(11, "explicit empty TO stays message-only");
            await clearToTargets(page);
            const messageOnlyText = `task-1691 message only ${nonce}`;
            const messageOnly = await sendChatMessage(
                page,
                messageOnlyText,
                ledger,
                "message-only",
            );
            expect(messageOnly.requestBody.toParticipantIds).toEqual([]);
            expect(messageOnly.response.status(), ledger.describe("message-only")).toBe(202);
            expect(messageOnly.body.status).toBe("message_only");
            expect(messageOnly.body.runId).toBeNull();
            expect(messageOnly.body.agentPrincipalId).toBeNull();
            await expectUserMessageText(page, messageOnlyText);
            await expect(page.getByTestId("chat-stop-button")).toHaveCount(0);
            const runsAfterMessageOnly = await readSessionRuns(
                request,
                trace,
                account,
                workspaceId,
                sessionId,
            );
            expect(
                runsAfterMessageOnly,
                "an explicit empty TO must not create an additional Run",
            ).toHaveLength(2);
            const rosterAfterMessageOnly = await getJson<{
                participants?: SessionParticipantRow[];
            }>(
                request,
                trace,
                "session-participants-after-message-only",
                `/api/v1/sessions/${sessionId}/participants`,
                account,
                workspaceId,
            );
            const storedDefaultTo = (rosterAfterMessageOnly.participants ?? []).filter(
                (participant) =>
                    participant.principalKind === "AGENT" &&
                    !participant.disabledAt &&
                    (participant.deliveryDefaults ?? []).includes("to"),
            );
            expect(
                storedDefaultTo.map((participant) => participant.principalId),
                "message-only must not erase the stored default TO",
            ).toEqual([leadId]);

            if (INSTALL_PLAYWRIGHT) {
                trace.enter(12, "Playwright MCP tools/list and tools/call");
                await exercisePlaywrightMcp(request, account, workspaceId);
            }
            const browserErrorsPath = join(
                process.env.XIHE_MOCK_OUTPUT_DIR ?? ".",
                "browser-errors.json",
            );
            writeFileSync(
                browserErrorsPath,
                `${JSON.stringify(
                    { consoleErrors, pageErrors, requestFailures, failedResponses },
                    null,
                    2,
                )}\n`,
                "utf8",
            );
        } catch (cause) {
            const failure = trace.failure(cause);
            console.error(JSON.stringify(trace.snapshot()));
            await test.info().attach("first-install-trace.json", {
                body: JSON.stringify(
                    {
                        ...trace.snapshot(),
                        failure: failure.message,
                        consoleErrors,
                        pageErrors,
                        requestFailures,
                        failedResponses,
                    },
                    null,
                    2,
                ),
                contentType: "application/json",
            });
            await ledger.attachOnFailure(test.info(), page, cause);
            throw failure;
        }
    });
});
