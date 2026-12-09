import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { existsSync, readFileSync } from "node:fs";
import { mkdir, readFile, writeFile } from "node:fs/promises";
import path from "node:path";
import {
    expect,
    test,
    type APIRequestContext,
    type BrowserContext,
    type Page,
} from "@playwright/test";
import {
    createSessionWithPrincipal,
    provisionWorkspaceAgentPrincipal,
} from "./helpers/agent-principal";
import {
    CP_URL,
    awaitOperationCompletedForRun,
    ensureAgentWorkspaceBinding,
    registerJourneyUser,
    seedPage,
    sendChat,
    waitForControlPlaneAgentReady,
    type JourneyContext,
} from "./helpers/journey";
import { generateE2EPassword } from "./helpers/password";
import { LONG_TIMEOUT_MS } from "../timeouts";

const UI_URL = `http://localhost:${process.env.XIHE_UI_PORT ?? "12750"}`;
const NOTEBOOK_PATH = "/api/v1/scratchpad/notebooks";
const NOTE_BODY_TAG = "E2E_PRIVATE_NOTE_BODY_";
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/u;

interface RunEvidence {
    kind: "agent_run" | "human_api";
    runId: string | null;
    instanceId: string;
    buildCommit: string;
    workspaceId: string;
    sessionId: string | null;
    principalId?: string;
}

interface RegisteredUser {
    accessToken: string;
    id: string;
    email: string;
    name: string;
}

interface NotebookMetadata {
    id: string | null;
    ownerPrincipalType: "user" | "agent_principal";
    ownerPrincipalId: string;
    revision: number;
    expiresAt: string | null;
    stats: {
        lines: number;
        nonEmptyLines: number;
        paragraphs: number;
        codePoints: number;
        utf8Bytes: number;
    };
    readable: boolean;
}

interface NotebookRead {
    text: string;
    revision: number;
    cursor: { revision: number; nextLine: number };
    stats: NotebookMetadata["stats"];
}

function requireIsolatedDatabase(): void {
    const container = process.env.XIHE_E2E_PG_CONTAINER;
    const database = process.env.XIHE_E2E_PG_DATABASE;
    const dbUser = process.env.XIHE_E2E_PG_USER;
    if (!container || !database || !dbUser) {
        throw new Error(
            "isolated PostgreSQL fixture metadata is unavailable; run via scripts/e2e-host.mjs",
        );
    }
    if (!process.env.XIHE_FAKE_LLM_PORT) {
        throw new Error(
            "XIHE_FAKE_LLM_PORT is unavailable; this privacy spec needs the fake provider lane",
        );
    }
}

/**
 * Acceptance evidence must name the isolated run, its artifact HEAD and its instance.
 * None of these may be invented from a dirty worktree or persisted as "unknown-run".
 */
function readHostRunEvidence(): { hostRoot: string; gitHead: string } {
    const runId = process.env.XIHE_E2E_RUN_ID ?? "";
    if (!runId) throw new Error("XIHE_E2E_RUN_ID is required for host evidence");
    const hostRoot =
        process.env.XIHE_WORKSPACE_HOST_ROOT ??
        path.resolve(process.cwd(), "../../.tmp/e2e-host", runId);
    const manifestPath = path.join(hostRoot, "logs", "artifacts.json");
    if (!existsSync(manifestPath)) {
        throw new Error(
            `host artifact manifest missing (${manifestPath}); boot via packages/xhkit/src/e2e-host.mts`,
        );
    }
    const manifest = JSON.parse(readFileSync(manifestPath, "utf8")) as {
        runId?: string;
        gitHead?: string;
    };
    expect(manifest.runId, "artifact manifest must name this run").toBe(runId);
    const gitHead = manifest.gitHead ?? "";
    expect(gitHead, "artifact manifest must carry the checkout HEAD").toMatch(/^[0-9a-f]{40}$/u);
    return { hostRoot, gitHead };
}

async function instanceIdentity(
    request: APIRequestContext,
    token: string,
): Promise<{ instanceId: string; createdAt: string }> {
    const response = await request.get(`${CP_URL}/api/v1/instance/identity`, {
        headers: { Authorization: `Bearer ${token}` },
    });
    expect(response.status(), await response.text()).toBe(200);
    const body = (await response.json()) as {
        instanceId: string;
        createdAt: string;
        schemaVersion: string | null;
    };
    expect(body.instanceId).toMatch(UUID_PATTERN);
    expect(body.createdAt).toBeTruthy();
    expect(body.schemaVersion).toBeNull();
    return { instanceId: body.instanceId, createdAt: body.createdAt };
}

async function registerUser(request: APIRequestContext, label: string): Promise<RegisteredUser> {
    const email = `${label}-${Date.now()}-${Math.floor(Math.random() * 10_000)}@test.com`;
    const response = await request.post(`${CP_URL}/api/v1/auth/register`, {
        data: { email, password: generateE2EPassword(), name: label },
    });
    expect(
        response.status(),
        `register failed for ${label}: ${response.status()} ${await response.text()}`,
    ).toBe(201);
    const body = (await response.json()) as {
        accessToken: string;
        user: { id: string };
    };
    return {
        accessToken: body.accessToken,
        id: body.user.id,
        email,
        name: label,
    };
}

async function seedHumanAuth(page: Page, user: RegisteredUser): Promise<void> {
    await page.addInitScript((auth) => {
        localStorage.setItem("xihe-token", auth.accessToken);
        localStorage.setItem(
            "xihe-user",
            JSON.stringify({ id: auth.id, email: auth.email, name: auth.name }),
        );
    }, user);
}

function queryIsolatedPostgres(sql: string): string {
    const container = process.env.XIHE_E2E_PG_CONTAINER;
    const database = process.env.XIHE_E2E_PG_DATABASE;
    const dbUser = process.env.XIHE_E2E_PG_USER;
    if (!container || !database || !dbUser) {
        throw new Error("isolated PostgreSQL fixture metadata is unavailable; run via e2e-host");
    }
    return execFileSync(
        process.platform === "win32" ? "docker.exe" : "docker",
        ["exec", container, "psql", "-X", "-A", "-t", "-U", dbUser, "-d", database, "-c", sql],
        { encoding: "utf8", timeout: LONG_TIMEOUT_MS, windowsHide: true },
    ).trim();
}

function sqlLiteral(value: string): string {
    return `'${value.replaceAll("'", "''")}'`;
}

function sqlUuid(value: string): string {
    return `${sqlLiteral(value)}::uuid`;
}

function notebookHeaders(token: string, workspaceId?: string): Record<string, string> {
    return {
        Authorization: `Bearer ${token}`,
        "Content-Type": "application/json",
        ...(workspaceId ? { "X-Workspace-Id": workspaceId } : {}),
    };
}

async function readNotebook(
    request: APIRequestContext,
    token: string,
    workspaceId?: string,
): Promise<NotebookMetadata> {
    const response = await request.get(`${CP_URL}${NOTEBOOK_PATH}`, {
        headers: notebookHeaders(token, workspaceId),
    });
    expect(response.status(), await response.text()).toBe(200);
    const list = (await response.json()) as { notebooks: NotebookMetadata[] };
    if (list.notebooks.length > 0) return list.notebooks[0]!;
    const created = await request.post(`${CP_URL}${NOTEBOOK_PATH}`, {
        headers: notebookHeaders(token, workspaceId),
        data: {
            title: "E2E notebook",
            body: "",
            operationKey: `create-${randomUUID()}`,
        },
    });
    expect(created.status(), await created.text()).toBe(201);
    return (await created.json()) as NotebookMetadata;
}

async function currentUserId(
    request: APIRequestContext,
    token: string,
    workspaceId: string,
): Promise<string> {
    const response = await request.get(`${CP_URL}/api/v1/auth/me`, {
        headers: notebookHeaders(token, workspaceId),
    });
    expect(response.status(), await response.text()).toBe(200);
    return ((await response.json()) as { id: string }).id;
}

async function appendNotebook(
    request: APIRequestContext,
    token: string,
    body: string,
    workspaceId?: string,
): Promise<NotebookMetadata> {
    const current = await readNotebook(request, token, workspaceId);
    const response = await request.post(`${CP_URL}${NOTEBOOK_PATH}/${current.id}/append`, {
        headers: notebookHeaders(token, workspaceId),
        data: { revision: current.revision, operationKey: `e2e-${randomUUID()}`, body },
    });
    expect(response.status(), await response.text()).toBe(200);
    return (await response.json()) as NotebookMetadata;
}

async function clearNotebook(
    request: APIRequestContext,
    token: string,
    workspaceId?: string,
): Promise<NotebookMetadata> {
    const current = await readNotebook(request, token, workspaceId);
    if (current.revision === 0) return current;
    const response = await request.post(`${CP_URL}${NOTEBOOK_PATH}/${current.id}/clear`, {
        headers: notebookHeaders(token, workspaceId),
        data: { revision: current.revision, operationKey: `e2e-clear-${randomUUID()}` },
    });
    expect(response.status(), await response.text()).toBe(200);
    return (await response.json()) as NotebookMetadata;
}

async function runAgentTurn(
    page: Page,
    request: APIRequestContext,
    token: string,
    workspaceId: string,
    sessionId: string,
    prompt: string,
    expectedReply: string,
): Promise<string> {
    await page.goto(`/workbench/${workspaceId}/session/${sessionId}`, { waitUntil: "load" });
    await expect(page.getByTestId("chat-input")).toBeVisible();
    const responsePromise = page.waitForResponse(
        (response) =>
            response.request().method() === "POST" &&
            new URL(response.url()).pathname === "/api/v1/chat",
    );
    await sendChat(page, prompt);
    const chatResponse = await responsePromise;
    expect(chatResponse.status(), await chatResponse.text()).toBe(202);
    const { runId } = (await chatResponse.json()) as { runId: string };
    expect(runId).toBeTruthy();
    await awaitOperationCompletedForRun(
        request,
        { Authorization: `Bearer ${token}`, "X-Workspace-Id": workspaceId },
        runId,
    );
    await expect(page.getByText(expectedReply, { exact: true })).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
    return runId;
}

async function actingUserAgent(
    request: APIRequestContext,
    journey: JourneyContext,
): Promise<string> {
    const principalId = await provisionWorkspaceAgentPrincipal(
        request,
        { accessToken: journey.authToken, workspaceId: journey.workspaceId },
        { name: `ScratchpadAgent${Date.now()}`, actions: ["read", "write"] },
    );
    queryIsolatedPostgres(
        `UPDATE agent_principals SET data_partition = 'acting_user' WHERE id = ${sqlUuid(principalId)}`,
    );
    await ensureAgentWorkspaceBinding(journey.workspaceId);
    await waitForControlPlaneAgentReady(
        request,
        notebookHeaders(journey.authToken, journey.workspaceId),
    );
    return principalId;
}

function notebookRowFor(ownerPrincipalId: string): string {
    return queryIsolatedPostgres(
        `SELECT coalesce(n.id::text, '') || E'\\t' || n.body_markdown ` +
            `FROM scratchpad_notebooks n JOIN scratchpad_containers c ON c.id = n.container_id ` +
            `WHERE c.owner_principal_type = 'user' ` +
            `AND c.owner_principal_id = ${sqlUuid(ownerPrincipalId)} ` +
            `ORDER BY n.updated_at DESC LIMIT 1`,
    );
}

function notebookBodyFor(ownerPrincipalId: string): string {
    const row = notebookRowFor(ownerPrincipalId);
    return row.includes("\t") ? row.slice(row.indexOf("\t") + 1) : "";
}

async function appendWithKey(
    request: APIRequestContext,
    token: string,
    input: { revision: number; operationKey: string; body: string },
): Promise<{ status: number; body: string }> {
    const current = await readNotebook(request, token);
    const response = await request.post(`${CP_URL}${NOTEBOOK_PATH}/${current.id}/append`, {
        headers: notebookHeaders(token),
        data: input,
    });
    return { status: response.status(), body: await response.text() };
}

test.describe("@host task-2205 scratchpad multi-notebook privacy", () => {
    test.describe.configure({ mode: "serial", retries: 0 });

    let owner: RegisteredUser | null = null;
    let other: BrowserContext | null = null;
    let bodyTag = "";
    let hostGitHead = "";
    let instanceId = "";
    const evidence: RunEvidence[] = [];

    test.beforeAll(() => {
        requireIsolatedDatabase();
        hostGitHead = readHostRunEvidence().gitHead;
    });

    test.afterEach(async ({ request }) => {
        if (other) {
            await other.close();
            other = null;
        }
        if (owner) {
            const cleared = await clearNotebook(request, owner.accessToken);
            expect(cleared.stats.lines, "teardown must leave the owner notebook empty").toBe(0);
            expect(notebookBodyFor(owner.id)).toBe("");
            const residue = queryIsolatedPostgres(
                `SELECT count(*) FROM scratchpad_notebooks WHERE body_markdown <> ''`,
            );
            expect(residue, "teardown must leave no non-empty notebook in the isolated DB").toBe(
                "0",
            );
        }
        owner = null;
        bodyTag = "";
    });

    test.afterAll(async () => {
        const runRoot = path.join(readHostRunEvidence().hostRoot, "scratchpad-privacy");
        await mkdir(runRoot, { recursive: true });
        const agentRuns = evidence.filter((entry) => entry.kind === "agent_run");
        expect(agentRuns, "the Agent privacy branch must record four runs").toHaveLength(4);
        expect(agentRuns.every((entry) => UUID_PATTERN.test(entry.runId ?? ""))).toBe(true);
        expect(instanceId).toMatch(UUID_PATTERN);
        const manifest = {
            runId: process.env.XIHE_E2E_RUN_ID,
            gitHead: hostGitHead,
            instanceId,
            llmMode: process.env.XIHE_E2E_LLM_MODE ?? null,
            recordedAt: new Date().toISOString(),
            runs: evidence,
        };
        await writeFile(
            path.join(runRoot, "manifest.json"),
            `${JSON.stringify(manifest, null, 2)}\n`,
            "utf8",
        );
        console.log(
            "[scratchpad-e2e] evidence " +
                JSON.stringify({
                    runId: manifest.runId,
                    instanceId,
                    gitHead: hostGitHead,
                    agentRuns: agentRuns.map((entry) => entry.runId),
                }),
        );
    });

    test("notebooks are owner-private, independently versioned and explicitly exported", async ({
        browser,
        page,
        request,
    }, testInfo) => {
        // timeout-exempt: two registered users, notebook reads and an explicit export in a headed host stack
        test.setTimeout(60_000);
        const ownerUser = await registerUser(request, "scratchpad-owner");
        const otherUser = await registerUser(request, "scratchpad-other");
        owner = ownerUser;
        instanceId = (await instanceIdentity(request, ownerUser.accessToken)).instanceId;
        bodyTag = randomUUID().replaceAll("-", "");
        const body = `${NOTE_BODY_TAG}${bodyTag}`;

        const pageErrors: string[] = [];
        const consoleErrors: string[] = [];
        const requestFailures: string[] = [];
        page.on("pageerror", (error) => pageErrors.push(error.message));
        page.on("console", (message) => {
            if (message.type() === "error") consoleErrors.push(message.text());
        });
        page.on("requestfailed", (failedRequest) => {
            requestFailures.push(`${failedRequest.method()} ${failedRequest.url()}`);
        });

        await page.setViewportSize({ width: 390, height: 844 });
        await seedHumanAuth(page, ownerUser);
        await page.goto(`${UI_URL}/resources/scratchpad`);
        await expect(page.getByTestId("scratchpad-page")).toBeVisible();
        await expect(page.getByTestId("scratchpad-empty")).toBeVisible();
        await expect(page.getByTestId("scratchpad-new")).toBeVisible();

        const createResponsePromise = page.waitForResponse(
            (response) =>
                response.request().method() === "POST" &&
                new URL(response.url()).pathname === NOTEBOOK_PATH,
        );
        await page.getByTestId("scratchpad-new").click();
        const createResponse = await createResponsePromise;
        expect(createResponse.status(), await createResponse.text()).toBe(201);
        await expect(page.getByTestId("scratchpad-body-input")).toBeVisible();

        const saveResponsePromise = page.waitForResponse(
            (response) =>
                response.request().method() === "PATCH" &&
                new URL(response.url()).pathname.startsWith(`${NOTEBOOK_PATH}/`),
        );
        await page.getByTestId("scratchpad-body-input").fill(body);
        await page.getByTestId("scratchpad-save").click();
        const saveResponse = await saveResponsePromise;
        expect(saveResponse.status(), await saveResponse.text()).toBe(200);
        const created = (await saveResponse.json()) as NotebookMetadata;
        expect(created.ownerPrincipalType).toBe("user");
        expect(created.ownerPrincipalId).toBe(ownerUser.id);
        expect(created.revision).toBe(1);
        expect(created.stats).toEqual({
            lines: 1,
            nonEmptyLines: 1,
            paragraphs: 1,
            codePoints: body.length,
            utf8Bytes: Buffer.byteLength(body, "utf8"),
        });
        await expect(page.getByTestId("scratchpad-stats")).toContainText("1");
        await page.screenshot({
            path: testInfo.outputPath("scratchpad-owner-390.png"),
            fullPage: true,
        });

        await page.reload();
        await expect(page.getByTestId("scratchpad-stats")).toBeVisible();
        await expect(page.getByTestId("scratchpad-body-input")).toHaveValue(
            expect.stringContaining(bodyTag),
        );

        const stale = await appendWithKey(request, ownerUser.accessToken, {
            revision: created.revision,
            operationKey: `stale-${randomUUID()}`,
            body: `${NOTE_BODY_TAG}STALE`,
        });
        expect(stale.status).toBe(409);
        expect((JSON.parse(stale.body) as { code?: string }).code).toBe("SCRATCHPAD_CONFLICT");

        const key = `idempotent-${randomUUID()}`;
        const original = `E2E_IDEMPOTENT_${bodyTag}`;
        const first = await appendWithKey(request, ownerUser.accessToken, {
            revision: created.revision,
            operationKey: key,
            body: original,
        });
        expect(first.status).toBe(200);
        const firstRevision = (JSON.parse(first.body) as NotebookMetadata).revision;
        expect(firstRevision).toBe(2);

        const replay = await appendWithKey(request, ownerUser.accessToken, {
            revision: firstRevision,
            operationKey: key,
            body: original,
        });
        expect(replay.status).toBe(200);
        expect((JSON.parse(replay.body) as NotebookMetadata).revision).toBe(firstRevision);
        expect(notebookBodyFor(ownerUser.id).match(/E2E_IDEMPOTENT_/gu) ?? []).toHaveLength(1);

        const reused = await appendWithKey(request, ownerUser.accessToken, {
            revision: firstRevision,
            operationKey: key,
            body: `${original}_DIFFERENT`,
        });
        expect(reused.status).toBe(409);
        expect((JSON.parse(reused.body) as { code?: string }).code).toBe(
            "SCRATCHPAD_IDEMPOTENCY_CONFLICT",
        );

        const downloadPromise = page.waitForEvent("download");
        await page.getByTestId("scratchpad-export").click();
        const download = await downloadPromise;
        expect(download.suggestedFilename()).toMatch(/\.md$/u);
        const downloadPath = await download.path();
        expect(downloadPath).not.toBeNull();
        const exported = await readFile(downloadPath!, "utf8");
        expect(exported.trimEnd().split("\n")).toEqual([body, original]);

        const otherContext = await browser.newContext();
        other = otherContext;
        const otherPage = await otherContext.newPage();
        await seedHumanAuth(otherPage, otherUser);
        await otherPage.goto(`${UI_URL}/resources/scratchpad`);
        await expect(otherPage.getByTestId("scratchpad-page")).toBeVisible();
        await expect(otherPage.getByTestId("scratchpad-empty")).toBeVisible();
        await expect(otherPage.getByText(body)).toHaveCount(0);
        const otherNotebook = await readNotebook(request, otherUser.accessToken);
        expect(otherNotebook.revision).toBe(0);
        expect(otherNotebook.ownerPrincipalId).toBe(otherUser.id);
        expect(otherNotebook.stats).toEqual({
            lines: 0,
            nonEmptyLines: 0,
            paragraphs: 0,
            codePoints: 0,
            utf8Bytes: 0,
        });
        expect(pageErrors).toEqual([]);
        expect(consoleErrors).toEqual([]);
        expect(requestFailures).toEqual([]);
        evidence.push({
            kind: "human_api",
            runId: null,
            instanceId,
            buildCommit: hostGitHead,
            workspaceId: "",
            sessionId: null,
        });
    });

    test("Agent append stays out of the provider prompt until an explicit read", async ({
        page,
        request,
    }) => {
        // timeout-exempt: a full Agent append round-trip plus an explicit read through a headed host stack
        test.setTimeout(60_000);
        const journey = await registerJourneyUser(request, "scratchpadAgentPrivacy");
        bodyTag = randomUUID().replaceAll("-", "");
        const ownerNotebookBody = `${NOTE_BODY_TAG}${bodyTag}`;
        const principalId = await actingUserAgent(request, journey);
        instanceId = (await instanceIdentity(request, journey.authToken)).instanceId;
        const ownerUserId = await currentUserId(request, journey.authToken, journey.workspaceId);
        owner = {
            accessToken: journey.authToken,
            id: ownerUserId,
            email: `scratchpad-agent-${bodyTag}@test.com`,
            name: "scratchpadAgentPrivacy",
        };
        seedPage(page, journey);

        const writeSessionId = await createSessionWithPrincipal(
            request,
            { accessToken: journey.authToken, workspaceId: journey.workspaceId },
            { principalId, title: `Scratchpad write ${bodyTag}`, workspaceId: journey.workspaceId },
        );
        const writeRunId = await runAgentTurn(
            page,
            request,
            journey.authToken,
            journey.workspaceId,
            writeSessionId,
            `XIHE-E2E-SCRATCHPAD-WRITE ${bodyTag}`,
            "SCRATCHPAD_WRITE_DONE",
        );
        evidence.push({
            kind: "agent_run",
            runId: writeRunId,
            instanceId,
            buildCommit: hostGitHead,
            workspaceId: journey.workspaceId,
            sessionId: writeSessionId,
            principalId,
        });
        const ownerNotebook = await readNotebook(request, journey.authToken);
        expect(ownerNotebook.ownerPrincipalType).toBe("user");
        expect(ownerNotebook.ownerPrincipalId).toBe(ownerUserId);
        expect(ownerNotebook.revision).toBe(1);
        expect(notebookRowFor(ownerUserId)).toContain(ownerNotebookBody);
        expect(
            queryIsolatedPostgres(
                `SELECT count(*) FROM scratchpad_notebooks n ` +
                    `JOIN scratchpad_containers c ON c.id = n.container_id ` +
                    `WHERE c.owner_principal_type = 'agent_principal' ` +
                    `AND c.owner_principal_id = ${sqlUuid(principalId)}`,
            ),
        ).toBe("0");

        const postWriteSessionId = await createSessionWithPrincipal(
            request,
            { accessToken: journey.authToken, workspaceId: journey.workspaceId },
            {
                principalId,
                title: `Scratchpad post-write ${bodyTag}`,
                workspaceId: journey.workspaceId,
            },
        );
        const postWriteRunId = await runAgentTurn(
            page,
            request,
            journey.authToken,
            journey.workspaceId,
            postWriteSessionId,
            `XIHE-E2E-SCRATCHPAD-CHECK ${bodyTag}`,
            "SCRATCHPAD_CONTEXT_CLEAR",
        );
        evidence.push({
            kind: "agent_run",
            runId: postWriteRunId,
            instanceId,
            buildCommit: hostGitHead,
            workspaceId: journey.workspaceId,
            sessionId: postWriteSessionId,
            principalId,
        });

        const readSessionId = await createSessionWithPrincipal(
            request,
            { accessToken: journey.authToken, workspaceId: journey.workspaceId },
            { principalId, title: `Scratchpad read ${bodyTag}`, workspaceId: journey.workspaceId },
        );
        const readRunId = await runAgentTurn(
            page,
            request,
            journey.authToken,
            journey.workspaceId,
            readSessionId,
            `XIHE-E2E-SCRATCHPAD-READ ${randomUUID()} ${bodyTag}`,
            "SCRATCHPAD_READ_CONFIRMED",
        );
        evidence.push({
            kind: "agent_run",
            runId: readRunId,
            instanceId,
            buildCommit: hostGitHead,
            workspaceId: journey.workspaceId,
            sessionId: readSessionId,
            principalId,
        });

        const freshSessionId = await createSessionWithPrincipal(
            request,
            { accessToken: journey.authToken, workspaceId: journey.workspaceId },
            { principalId, title: `Scratchpad fresh ${bodyTag}`, workspaceId: journey.workspaceId },
        );
        const freshRunId = await runAgentTurn(
            page,
            request,
            journey.authToken,
            journey.workspaceId,
            freshSessionId,
            `XIHE-E2E-SCRATCHPAD-CHECK ${bodyTag}`,
            "SCRATCHPAD_CONTEXT_CLEAR",
        );
        evidence.push({
            kind: "agent_run",
            runId: freshRunId,
            instanceId,
            buildCommit: hostGitHead,
            workspaceId: journey.workspaceId,
            sessionId: freshSessionId,
            principalId,
        });
    });

    test("A/B owners cannot read each other and teardown removes the body", async ({ request }) => {
        // timeout-exempt: two isolated owners, two instance reads and a teardown assertion
        test.setTimeout(60_000);
        const ownerA = await registerUser(request, "scratchpad-a");
        const ownerB = await registerUser(request, "scratchpad-b");
        owner = ownerA;
        bodyTag = randomUUID().replaceAll("-", "");
        const body = `${NOTE_BODY_TAG}${bodyTag}`;
        await appendNotebook(request, ownerA.accessToken, body);

        const notebookA = await readNotebook(request, ownerA.accessToken);
        const notebookB = await readNotebook(request, ownerB.accessToken);
        expect(notebookA.ownerPrincipalId).toBe(ownerA.id);
        expect(notebookA.revision).toBe(1);
        expect(notebookB.ownerPrincipalId).toBe(ownerB.id);
        expect(notebookB.revision).toBe(0);

        const readA = await request.get(
            `${CP_URL}${NOTEBOOK_PATH}/${notebookA.id}/read?mode=lines`,
            {
                headers: notebookHeaders(ownerA.accessToken),
            },
        );
        expect(readA.status(), await readA.text()).toBe(200);
        expect(((await readA.json()) as NotebookRead).text).toContain(body);

        const readB = await request.get(
            `${CP_URL}${NOTEBOOK_PATH}/${notebookB.id}/read?mode=lines`,
            {
                headers: notebookHeaders(ownerB.accessToken),
            },
        );
        expect(readB.status(), await readB.text()).toBe(200);
        const viewB = (await readB.json()) as NotebookRead;
        expect(viewB.text).not.toContain(body);
        expect(viewB.revision).toBe(0);
        expect(notebookRowFor(ownerB.id)).toBe("");

        const cleared = await clearNotebook(request, ownerA.accessToken);
        expect(cleared.stats.lines).toBe(0);
        expect(notebookBodyFor(ownerA.id)).toBe("");
        expect(notebookBodyFor(ownerB.id)).toBe("");
        evidence.push({
            kind: "human_api",
            runId: null,
            instanceId,
            buildCommit: hostGitHead,
            workspaceId: "",
            sessionId: null,
        });
    });
});
