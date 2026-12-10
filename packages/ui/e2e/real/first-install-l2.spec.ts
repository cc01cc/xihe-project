// timeout-exempt: first-install L2 polls PostgreSQL after a real onboarding registration (budgets are env-driven).
/**
 * task-1692 | first-install L2: real PostgreSQL seed contract after onboarding.
 *
 * Lane:
 *   XIHE_SEED_ADMIN=false XIHE_E2E_FIRST_INSTALL=1 \
 *     node scripts/e2e-host.mjs --jar-mode=use --llm-mode=mock --retries=0 \
 *       e2e/real/first-install-l2.spec.ts
 *
 * This spec owns the database and CP-contract half of first install. It deliberately does not
 * replay the packaged UI journey (that is `goldpath-first-install.spec.ts`). The criteria are:
 *
 *   - users=1; workspaces=1 (`Default workspace`, direct attach, idempotency key present);
 *   - provider_connections=2 (deepseek + opencode-go), both INSTANCE/default/UNVERIFIED;
 *     DeepSeek verify later promotes only that row to READY/chat; OpenCode Go stays UNVERIFIED;
 *   - agent_principals=3 (Lead/WorkerA/WorkerB), all deepseek/deepseek-flash;
 *   - `agent-config.defaultAgentPrincipalId` points at Lead;
 *   - the DeepSeek catalog declares `defaultModel=deepseek-flash` and the seed log says
 *     `pendingModelIntent=false` (D-1917's no-model branch is not the first-install path);
 *   - a session created with the default Agent stores Lead as its default TO; a message without
 *     an explicit TO therefore creates exactly one Lead Run instead of `message_only`;
 *   - an explicit `toParticipantIds: []` still stores a `message_only` turn with no additional
 *     Run, and does not erase the stored default TO;
 *   - a second registration stays USER and adds no connection or workspace.
 */
import { execFileSync } from "node:child_process";
import { existsSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import path from "node:path";

import { expect, test, type APIRequestContext } from "@playwright/test";

import { CP_URL } from "./helpers/journey";
import { generateE2EPassword } from "./helpers/password";
import { openSessionSse } from "./helpers/sse";
import { LONG_TIMEOUT_MS } from "../timeouts";

const ENABLED = process.env.XIHE_E2E_FIRST_INSTALL === "1";
const SEED_ADMIN = process.env.XIHE_SEED_ADMIN ?? "";
const PROFILE = process.env.XIHE_E2E_PROFILE ?? "all";
const RUN_ID = process.env.XIHE_E2E_RUN_ID ?? "";
const PG_CONTAINER = process.env.XIHE_E2E_PG_CONTAINER ?? "";
const PG_DATABASE = process.env.XIHE_E2E_PG_DATABASE ?? "";
const PG_USER = process.env.XIHE_E2E_PG_USER ?? "xihe";
const UUID_RE = /^[0-9a-f-]{36}$/i;
const TERMINAL_RUN_STATUSES = new Set(["succeeded", "failed", "partial", "ambiguous", "cancelled"]);
const HOST_ROOT =
    process.env.XIHE_WORKSPACE_HOST_ROOT ??
    path.resolve(process.cwd(), "../../.tmp/e2e-host", RUN_ID || "unknown-run");
const EVIDENCE_DIR = process.env.XIHE_FIRST_INSTALL_EVIDENCE_DIR
    ? path.resolve(process.env.XIHE_FIRST_INSTALL_EVIDENCE_DIR)
    : path.resolve(process.cwd(), "../../.tmp/first-install-l2");

const BUDGET = {
    test: Number(process.env.XIHE_FIRST_INSTALL_TEST_MS ?? 240000),
    seed: Number(process.env.XIHE_FIRST_INSTALL_WAIT_MS ?? 60000),
    short: Number(process.env.XIHE_FIRST_INSTALL_SHORT_MS ?? 15000),
};

let closeSse: (() => void) | null = null;

test.afterAll(() => {
    closeSse?.();
    closeSse = null;
});

type Status = "PASS" | "FAIL";

interface Check {
    check: string;
    expected: string;
    observed: string;
    status: Status;
    at: string;
}

interface RegisterBody {
    accessToken: string;
    user: {
        id: string;
        capabilities?: { isInstanceAdmin?: boolean; isInstanceSuper?: boolean };
    };
}

interface SessionBody {
    id?: string;
    sessionId?: string;
    agentPrincipalId?: string;
    workspaceId?: string;
}

interface BranchBody {
    items?: Array<{ branchId?: string; parentBranchId?: string | null }>;
}

interface ChatBody {
    status?: string;
    sessionId?: string;
    messageId?: string;
    runId?: string | null;
    agentPrincipalId?: string | null;
}

interface CatalogProvider {
    id?: string;
    models?: unknown;
    defaultModel?: unknown;
}

function psql(sql: string): string[][] {
    const out = execFileSync(
        "docker",
        [
            "exec",
            PG_CONTAINER,
            "psql",
            "-U",
            PG_USER,
            "-d",
            PG_DATABASE,
            "-tA",
            "-F",
            "|~|",
            "-c",
            sql,
        ],
        { encoding: "utf8", windowsHide: true },
    ).trim();
    if (!out) return [];
    return out
        .split(/\r?\n/)
        .map((line) => line.split("|~|"))
        .filter((row) => row.length > 1 || (row[0] ?? "") !== "");
}

function scalar(sql: string): string {
    return psql(sql)[0]?.[0] ?? "";
}

async function pollUntil<T>(
    probe: () => Promise<T> | T,
    predicate: (value: T) => boolean,
    timeoutMs: number,
    intervalMs = 1000,
): Promise<{ ok: boolean; value: T; waitedMs: number }> {
    const began = Date.now();
    let value = await probe();
    for (;;) {
        if (predicate(value)) return { ok: true, value, waitedMs: Date.now() - began };
        if (Date.now() - began > timeoutMs)
            return { ok: false, value, waitedMs: Date.now() - began };
        await new Promise((resolve) => setTimeout(resolve, intervalMs));
        value = await probe();
    }
}

function scanCpLogs(pattern: RegExp): { hits: number; lines: string[] } {
    const logsDir = path.join(HOST_ROOT, "logs");
    if (!existsSync(logsDir)) return { hits: 0, lines: [] };
    const lines: string[] = [];
    for (const entry of readdirSync(logsDir)) {
        if (!entry.endsWith(".log")) continue;
        for (const line of readFileSync(path.join(logsDir, entry), "utf8").split(/\r?\n/)) {
            if (pattern.test(line)) lines.push(`${entry}: ${line.slice(0, 500)}`);
        }
    }
    return { hits: lines.length, lines };
}

function authHeaders(accessToken: string, workspaceId?: string): Record<string, string> {
    const headers: Record<string, string> = { Authorization: `Bearer ${accessToken}` };
    if (workspaceId) headers["X-Workspace-Id"] = workspaceId;
    return headers;
}

async function register(request: APIRequestContext, tag: string): Promise<RegisterBody> {
    const email = `${tag}-${Date.now()}@test.com`;
    const response = await request.post(`${CP_URL}/api/v1/auth/register`, {
        data: {
            email,
            password: generateE2EPassword(),
            name: tag,
            username: `${tag}${Date.now()}`.replace(/[^A-Za-z0-9]/g, "").slice(0, 24),
        },
        timeout: LONG_TIMEOUT_MS,
    });
    expect(
        [200, 201],
        `register(${tag}) failed: ${response.status()} ${await response.text()}`,
    ).toContain(response.status());
    return (await response.json()) as RegisterBody;
}

test.describe.configure({ mode: "serial", retries: 0, timeout: BUDGET.test });

test.describe("task-1692 first-install L2 — real PG seed, default TO, and message-only @host", () => {
    test.skip(!ENABLED, "set XIHE_E2E_FIRST_INSTALL=1");
    test.skip(SEED_ADMIN !== "false", "requires XIHE_SEED_ADMIN=false on the runner");
    test.skip(PROFILE !== "host", "first-install L2 is a @host lane");
    test.skip(!RUN_ID, "requires the isolated host stack (XIHE_E2E_RUN_ID)");
    test.skip(!PG_CONTAINER || !PG_DATABASE, "requires XIHE_E2E_PG_CONTAINER/DATABASE");

    test("onboarding seeds the two connections, default workspace, three Agents, Lead default, and a default-TO Run", async ({
        request,
    }) => {
        const began = Date.now();
        const checks: Check[] = [];
        const record = (check: string, expected: string, observed: string, status: Status) =>
            checks.push({ check, expected, observed, status, at: new Date().toISOString() });

        const bootstrap = await request.get(`${CP_URL}/api/v1/auth/bootstrap-status`, {
            timeout: LONG_TIMEOUT_MS,
        });
        const bootstrapText = await bootstrap.text();
        record(
            "fresh instance bootstrap-status",
            "HTTP 200 with initialized=false before the first registration",
            `HTTP ${bootstrap.status()} ${bootstrapText.slice(0, 200)}`,
            bootstrap.status() === 200 && JSON.parse(bootstrapText).initialized === false
                ? "PASS"
                : "FAIL",
        );

        const first = await register(request, "firstadmin");
        const firstId = first.user.id;
        record(
            "first registration is instance administrator",
            "user.capabilities.isInstanceAdmin=true",
            JSON.stringify(first.user.capabilities),
            first.user.capabilities?.isInstanceAdmin === true ? "PASS" : "FAIL",
        );

        const seeded = await pollUntil(
            () => {
                const users = Number(scalar("SELECT count(*) FROM users"));
                const workspaces = Number(
                    scalar("SELECT count(*) FROM workspaces WHERE deleted_at IS NULL"),
                );
                const connections = Number(scalar("SELECT count(*) FROM provider_connections"));
                return { users, workspaces, connections };
            },
            (value) => value.users === 1 && value.workspaces === 1 && value.connections === 2,
            BUDGET.seed,
        );
        record(
            "first-run row counts",
            "users=1 workspaces=1 provider_connections=2",
            JSON.stringify({ ...seeded.value, waitedMs: seeded.waitedMs }),
            seeded.ok ? "PASS" : "FAIL",
        );

        const identity = scalar("SELECT instance_id FROM instance_identity WHERE id = 1");
        const connections = psql(
            "SELECT provider_id, connection_key, status, owner_type, owner_id " +
                "FROM provider_connections ORDER BY provider_id",
        );
        const connectionFacts = connections.map(([provider, key, status, ownerType, ownerId]) => ({
            provider,
            key,
            status,
            ownerType,
            ownerId,
        }));
        const deepseek = connectionFacts.find((row) => row.provider === "deepseek");
        const opencode = connectionFacts.find((row) => row.provider === "opencode-go");
        record(
            "two instance provider connections",
            "the seed set contains deepseek + opencode-go, both default/UNVERIFIED, owner=INSTANCE/identity;" +
                " DeepSeek verify later leaves it as the only READY chat connection",
            `identity=${identity} rows=${JSON.stringify(connectionFacts)}`,
            seeded.value.connections === 2 &&
                identity !== "" &&
                deepseek?.key === "default" &&
                deepseek?.status === "UNVERIFIED" &&
                deepseek?.ownerType === "INSTANCE" &&
                deepseek?.ownerId === identity &&
                opencode?.key === "default" &&
                opencode?.status === "UNVERIFIED" &&
                opencode?.ownerType === "INSTANCE" &&
                opencode?.ownerId === identity
                ? "PASS"
                : "FAIL",
        );

        const workspace =
            psql(
                "SELECT id, name, storage_mode, create_idempotency_key " +
                    "FROM workspaces WHERE deleted_at IS NULL",
            )[0] ?? [];
        const workspaceId = workspace[0] ?? "";
        record(
            "default workspace",
            "one row: Default workspace / direct_attach / first-run-seed-default-workspace",
            JSON.stringify(workspace),
            seeded.value.workspaces === 1 &&
                workspace[1] === "Default workspace" &&
                workspace[2] === "direct_attach" &&
                workspace[3] === "first-run-seed-default-workspace" &&
                workspaceId !== ""
                ? "PASS"
                : "FAIL",
        );

        const workspaceAgents = Number(
            scalar(
                "SELECT count(*) FROM workspace_agents WHERE workspace_id = '" + workspaceId + "'",
            ),
        );
        record(
            "default workspace materialises the default Agent set",
            "workspace_agents=3",
            `workspaceId=${workspaceId} workspace_agents=${workspaceAgents}`,
            workspaceAgents === 3 ? "PASS" : "FAIL",
        );

        const agents = psql(
            "SELECT id, name, coalesce(default_model_provider,''), " +
                "coalesce(default_model_name,'') FROM agent_principals " +
                `WHERE created_by_user_id = '${firstId}' ORDER BY name`,
        );
        const lead = agents.find((row) => row[1] === "Lead");
        const leadId = lead?.[0] ?? "";
        const agentNames = agents.map((row) => row[1]);
        const agentModels = agents.map((row) => `${row[2]}/${row[3]}`);
        record(
            "three seeded Agents with DeepSeek Flash",
            "Lead, WorkerA, WorkerB; every model deepseek/deepseek-flash",
            JSON.stringify({ names: agentNames, models: agentModels, leadId }),
            agents.length === 3 &&
                JSON.stringify(agentNames) === JSON.stringify(["Lead", "WorkerA", "WorkerB"]) &&
                agentModels.every((model) => model === "deepseek/deepseek-flash") &&
                leadId !== ""
                ? "PASS"
                : "FAIL",
        );

        const defaultAgent = scalar(
            "SELECT config_value FROM config WHERE layer = 'instance' " +
                "AND domain = 'agent-config' AND config_key = 'defaultAgentPrincipalId'",
        );
        record(
            "default Agent points at Lead",
            "agent-config.defaultAgentPrincipalId = Lead principal id",
            `config=${defaultAgent} lead=${leadId}`,
            defaultAgent !== "" && defaultAgent === leadId ? "PASS" : "FAIL",
        );

        const catalogResponse = await request.get(`${CP_URL}/api/v1/provider-catalog`, {
            headers: authHeaders(first.accessToken),
            timeout: LONG_TIMEOUT_MS,
        });
        const catalogText = await catalogResponse.text();
        const catalogBody = (() => {
            try {
                return JSON.parse(catalogText) as { providers?: CatalogProvider[] };
            } catch {
                return null;
            }
        })();
        const catalogProviders = Array.isArray(catalogBody?.providers)
            ? catalogBody!.providers!
            : [];
        const deepseekCatalog = catalogProviders.find((provider) => provider.id === "deepseek");
        const catalogModels = Array.isArray(deepseekCatalog?.models)
            ? deepseekCatalog!.models!.filter((model): model is string => typeof model === "string")
            : [];
        const catalogDefault =
            typeof deepseekCatalog?.defaultModel === "string" ? deepseekCatalog.defaultModel : "";
        record(
            "DeepSeek catalog declares the first-run default",
            "models contains deepseek-flash; defaultModel=deepseek-flash",
            `HTTP ${catalogResponse.status()} defaultModel=${catalogDefault} models=${JSON.stringify(catalogModels)}`,
            catalogResponse.ok() &&
                catalogDefault === "deepseek-flash" &&
                catalogModels.includes("deepseek-flash")
                ? "PASS"
                : "FAIL",
        );

        const seedLog = await pollUntil(
            () => scanCpLogs(/event=first_run_content_seeded/),
            (scan) => scan.hits > 0,
            BUDGET.short,
        );
        const pendingFalse = scanCpLogs(
            /event=first_run_content_seeded.*pendingModelIntent=false/,
        ).hits;
        const pendingTrue = scanCpLogs(
            /event=first_run_content_seeded.*pendingModelIntent=true/,
        ).hits;
        const pendingWarn = scanCpLogs(/model intent 待绑定/).hits;
        record(
            "first-run model intent is resolved",
            "pendingModelIntent=false and no 待绑定 warning after catalog defaultModel",
            `seedHits=${seedLog.value.hits} false=${pendingFalse} true=${pendingTrue} warn=${pendingWarn}`,
            seedLog.ok && pendingFalse > 0 && pendingTrue === 0 && pendingWarn === 0
                ? "PASS"
                : "FAIL",
        );

        const sessionResponse = await request.post(
            `${CP_URL}/api/v1/workspaces/${workspaceId}/sessions`,
            {
                headers: authHeaders(first.accessToken, workspaceId),
                data: { title: "first-install-l2", agentPrincipalId: leadId },
                timeout: LONG_TIMEOUT_MS,
            },
        );
        const sessionText = await sessionResponse.text();
        const sessionBody = (() => {
            try {
                return JSON.parse(sessionText) as SessionBody;
            } catch {
                return null;
            }
        })();
        const sessionId = sessionBody?.id ?? sessionBody?.sessionId ?? "";
        record(
            "session created with the default Agent",
            "HTTP 201, workspace matches, bound Agent=Lead",
            `HTTP ${sessionResponse.status()} ${sessionText.slice(0, 300)}`,
            sessionResponse.status() === 201 &&
                sessionId !== "" &&
                sessionBody?.workspaceId === workspaceId &&
                sessionBody?.agentPrincipalId === leadId
                ? "PASS"
                : "FAIL",
        );

        const branchesResponse = await request.get(
            `${CP_URL}/api/v1/sessions/${sessionId}/branches`,
            {
                headers: authHeaders(first.accessToken, workspaceId),
                timeout: LONG_TIMEOUT_MS,
            },
        );
        const branchesText = await branchesResponse.text();
        const branchesBody = (() => {
            try {
                return JSON.parse(branchesText) as BranchBody;
            } catch {
                return null;
            }
        })();
        const rootBranch = (branchesBody?.items ?? []).find((branch) => !branch.parentBranchId);
        const branchId = rootBranch?.branchId ?? "";
        record(
            "root branch is readable",
            "one branch with parentBranchId=null",
            `HTTP ${branchesResponse.status()} branchId=${branchId} ${branchesText.slice(0, 200)}`,
            branchesResponse.ok() && branchId !== "" ? "PASS" : "FAIL",
        );

        const defaultToRows = psql(
            "SELECT principal_id FROM session_participants WHERE session_id = '" +
                sessionId +
                "' AND principal_kind = 'AGENT' AND delivery_defaults @> ARRAY['to']::text[]",
        );
        record(
            "session stores Lead as its default TO",
            "one AGENT row with delivery_defaults containing to; principal_id=Lead",
            JSON.stringify(defaultToRows),
            defaultToRows.length === 1 && defaultToRows[0][0] === leadId ? "PASS" : "FAIL",
        );

        // A Run submission has an active-SSE gate; message-only sends do not. Keep one
        // subscription alive for the default-TO run and dispose it after the file finishes.
        closeSse = await openSessionSse(sessionId, first.accessToken, {
            "X-Workspace-Id": workspaceId,
        });

        const chatResponse = await request.post(`${CP_URL}/api/v1/chat`, {
            headers: authHeaders(first.accessToken, workspaceId),
            data: {
                sessionId,
                branchId,
                content: "first-install-l2 message without an explicit TO",
            },
            timeout: LONG_TIMEOUT_MS,
        });
        const chatText = await chatResponse.text();
        const chatBody = (() => {
            try {
                return JSON.parse(chatText) as ChatBody;
            } catch {
                return null;
            }
        })();
        const runId = typeof chatBody?.runId === "string" ? chatBody.runId : "";
        record(
            "message without explicit TO starts the default Lead Run",
            "HTTP 202, runId=<uuid>, agentPrincipalId=Lead, status!=message_only, messageId present",
            `HTTP ${chatResponse.status()} ${chatText.slice(0, 300)}`,
            chatResponse.status() === 202 &&
                UUID_RE.test(runId) &&
                chatBody?.agentPrincipalId === leadId &&
                chatBody?.status !== "message_only" &&
                typeof chatBody?.messageId === "string" &&
                chatBody.messageId.length > 0
                ? "PASS"
                : "FAIL",
        );

        const runRow = runId
            ? (psql(
                  "SELECT agent_principal_id, status FROM chat_runs WHERE id = '" + runId + "'",
              )[0] ?? [])
            : [];
        const runsAfterDefault = Number(
            scalar("SELECT count(*) FROM chat_runs WHERE session_id = '" + sessionId + "'"),
        );
        const userAfterDefault = Number(
            scalar(
                "SELECT count(*) FROM messages WHERE session_id = '" +
                    sessionId +
                    "' AND role = 'USER'",
            ),
        );
        const assistantAfterDefault = Number(
            scalar(
                "SELECT count(*) FROM messages WHERE session_id = '" +
                    sessionId +
                    "' AND role = 'ASSISTANT'",
            ),
        );
        record(
            "default TO creates exactly one durable Run",
            "chat_runs=1; USER=1; ASSISTANT=0|1; the wire Run already names Lead",
            JSON.stringify({
                runRow,
                runsAfterDefault,
                userAfterDefault,
                assistantAfterDefault,
            }),
            runsAfterDefault === 1 &&
                userAfterDefault === 1 &&
                (assistantAfterDefault === 0 || assistantAfterDefault === 1)
                ? "PASS"
                : "FAIL",
        );

        const settled = runId
            ? await pollUntil(
                  () => scalar("SELECT status FROM chat_runs WHERE id = '" + runId + "'"),
                  (status) => TERMINAL_RUN_STATUSES.has(status),
                  BUDGET.seed,
              )
            : { ok: false, value: "", waitedMs: 0 };
        const settledRow = runId
            ? (psql(
                  "SELECT agent_principal_id, status FROM chat_runs WHERE id = '" + runId + "'",
              )[0] ?? [])
            : [];
        record(
            "default Lead Run settles",
            "terminal status; when succeeded, run.agent_principal_id=Lead",
            JSON.stringify({ settled, settledRow }),
            settled.ok && (settled.value !== "succeeded" || settledRow[0] === leadId)
                ? "PASS"
                : "FAIL",
        );

        const messageOnlyResponse = await request.post(`${CP_URL}/api/v1/chat`, {
            headers: authHeaders(first.accessToken, workspaceId),
            data: {
                sessionId,
                branchId,
                content: "first-install-l2 explicit empty TO",
                toParticipantIds: [],
            },
            timeout: LONG_TIMEOUT_MS,
        });
        const messageOnlyText = await messageOnlyResponse.text();
        const messageOnlyBody = (() => {
            try {
                return JSON.parse(messageOnlyText) as ChatBody;
            } catch {
                return null;
            }
        })();
        record(
            "explicit empty TO stays message-only",
            "HTTP 202, status=message_only, runId=null, agentPrincipalId=null, messageId present",
            `HTTP ${messageOnlyResponse.status()} ${messageOnlyText.slice(0, 300)}`,
            messageOnlyResponse.status() === 202 &&
                messageOnlyBody?.status === "message_only" &&
                messageOnlyBody?.runId === null &&
                messageOnlyBody?.agentPrincipalId === null &&
                typeof messageOnlyBody?.messageId === "string" &&
                messageOnlyBody.messageId.length > 0
                ? "PASS"
                : "FAIL",
        );

        const runsAfterMessageOnly = Number(
            scalar("SELECT count(*) FROM chat_runs WHERE session_id = '" + sessionId + "'"),
        );
        const userAfterMessageOnly = Number(
            scalar(
                "SELECT count(*) FROM messages WHERE session_id = '" +
                    sessionId +
                    "' AND role = 'USER'",
            ),
        );
        const assistantAfterMessageOnly = Number(
            scalar(
                "SELECT count(*) FROM messages WHERE session_id = '" +
                    sessionId +
                    "' AND role = 'ASSISTANT'",
            ),
        );
        const defaultToAfterMessageOnly = psql(
            "SELECT principal_id FROM session_participants WHERE session_id = '" +
                sessionId +
                "' AND principal_kind = 'AGENT' AND delivery_defaults @> ARRAY['to']::text[]",
        );
        record(
            "explicit empty TO adds one USER message and no Run",
            "chat_runs unchanged; USER=2; ASSISTANT unchanged; stored default TO still Lead",
            JSON.stringify({
                runsAfterMessageOnly,
                userAfterMessageOnly,
                assistantAfterMessageOnly,
                defaultToAfterMessageOnly,
            }),
            runsAfterMessageOnly === runsAfterDefault &&
                userAfterMessageOnly === 2 &&
                assistantAfterMessageOnly === assistantAfterDefault &&
                defaultToAfterMessageOnly.length === 1 &&
                defaultToAfterMessageOnly[0][0] === leadId
                ? "PASS"
                : "FAIL",
        );

        const second = await register(request, "seconduser");
        record(
            "second registration stays USER",
            "user.capabilities.isInstanceAdmin=false",
            JSON.stringify(second.user.capabilities),
            second.user.capabilities?.isInstanceAdmin === false ? "PASS" : "FAIL",
        );
        const afterSecond = {
            users: Number(scalar("SELECT count(*) FROM users")),
            workspaces: Number(scalar("SELECT count(*) FROM workspaces WHERE deleted_at IS NULL")),
            connections: Number(scalar("SELECT count(*) FROM provider_connections")),
        };
        record(
            "second account adds no connection or workspace",
            "users=2, workspaces=1, provider_connections=2",
            JSON.stringify(afterSecond),
            afterSecond.users === 2 && afterSecond.workspaces === 1 && afterSecond.connections === 2
                ? "PASS"
                : "FAIL",
        );

        const ownerPointer = scalar("SELECT owner_user_id FROM instance_owner WHERE id = 1");
        record(
            "instance_owner points at the first account",
            "owner_user_id = first user id",
            `owner=${ownerPointer} first=${firstId}`,
            ownerPointer === firstId ? "PASS" : "FAIL",
        );

        const audit = psql(
            "SELECT user_id, action, left(coalesce(details,''),200) FROM audit_logs " +
                "WHERE action = 'instance_admin_bootstrapped' ORDER BY created_at",
        );
        record(
            "instance_admin_bootstrapped audit row",
            ">=1 row with user_id = first account",
            JSON.stringify(audit),
            audit.length >= 1 && audit[0][0] === firstId ? "PASS" : "FAIL",
        );

        mkdirSync(EVIDENCE_DIR, { recursive: true });
        const evidenceFile = path.join(
            EVIDENCE_DIR,
            `run-${new Date().toISOString().replace(/[-:.TZ]/g, "")}.json`,
        );
        writeFileSync(
            evidenceFile,
            `${JSON.stringify(
                {
                    card: "task-1692",
                    runId: RUN_ID,
                    stack: RUN_ID,
                    seedAdmin: SEED_ADMIN,
                    elapsedMs: Date.now() - began,
                    seed: {
                        counts: seeded.value,
                        identity,
                        connections: connectionFacts,
                        workspace: {
                            id: workspaceId,
                            name: workspace[1],
                            storageMode: workspace[2],
                            idempotencyKey: workspace[3],
                        },
                        agents: { names: agentNames, models: agentModels, leadId },
                        defaultAgent,
                        catalog: {
                            status: catalogResponse.status(),
                            defaultModel: catalogDefault,
                            models: catalogModels,
                        },
                        modelIntent: {
                            pendingFalse,
                            pendingTrue,
                            pendingWarn,
                        },
                    },
                    defaultToRun: {
                        sessionId,
                        branchId,
                        response: chatBody,
                        runRow,
                        settledRow,
                        terminalStatus: settled.value,
                        runs: runsAfterDefault,
                        userMessages: userAfterDefault,
                        assistantMessages: assistantAfterDefault,
                    },
                    messageOnly: {
                        response: messageOnlyBody,
                        runs: runsAfterMessageOnly,
                        userMessages: userAfterMessageOnly,
                        assistantMessages: assistantAfterMessageOnly,
                        storedDefaultTo: defaultToAfterMessageOnly,
                    },
                    checks,
                },
                null,
                2,
            )}\n`,
            "utf8",
        );

        const failed = checks.filter((check) => check.status === "FAIL");
        expect(failed, JSON.stringify(checks, null, 2)).toHaveLength(0);
    });
});
