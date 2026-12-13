/**
 * journey 夹具的 CP 账号注册、默认连接与 root branch 读取。
 *
 * <p>由 `journey.ts` 拆分而来。
 */
import { execSync } from "node:child_process";
import { readFileSync } from "node:fs";
import path from "node:path";
import { generateE2EPassword } from "./password";
import { expect, type APIRequestContext } from "@playwright/test";
import { ensureWorkspace } from "./workspace";
// Shared helpers for journey-* Host specs.
// The journey specs previously duplicated registration, page seeding, chat
// send, and terminal-state polling; this module is their single source.

export const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;

export function evidenceDir(name: string): string {
    return path.resolve(process.cwd(), "../../.local/evidence", name);
}

export interface JourneyContext {
    authToken: string;
    workspaceId: string;
    headers: Record<string, string>;
}

/** Wait for CP's cached Agent health, which gates chat admission, after an Agent rebind. */
export async function waitForControlPlaneAgentReady(
    request: APIRequestContext,
    headers: Record<string, string>,
    timeoutMs = 45_000,
): Promise<void> {
    let lastObserved = "unobserved";
    await expect
        .poll(
            async () => {
                try {
                    const response = await request.get(`${CP_URL}/api/v1/status`, { headers });
                    if (!response.ok()) {
                        lastObserved = `HTTP ${response.status()}`;
                        return "unavailable";
                    }
                    const body = (await response.json()) as {
                        services?: Array<{
                            key: string;
                            status?: string;
                            liveness?: string;
                            llmReady?: string;
                        }>;
                    };
                    const agent = body.services?.find((service) => service.key === "agent");
                    lastObserved = agent
                        ? `${agent.status}/${agent.liveness}/${agent.llmReady}`
                        : "Agent entry missing";
                    return lastObserved;
                } catch (cause) {
                    lastObserved = cause instanceof Error ? cause.message : String(cause);
                    return "unavailable";
                }
            },
            {
                timeout: timeoutMs, // timeout-exempt: boot（CP agent readiness 轮询）
                intervals: [250, 500, 1000, 2000],
                message: `CP Agent readiness did not reach up/up/ready; last observation: ${lastObserved}`,
            },
        )
        .toBe("up/up/ready");
}

/** Register a fresh user (one per spec — the Agent binds one workspace per process). */
export async function registerJourneyUser(
    request: APIRequestContext,
    name: string,
): Promise<JourneyContext> {
    const password = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();
    const reg = await request.post(`${CP_URL}/api/v1/auth/register`, {
        data: { email: `${name}-${Date.now()}@test.com`, password, name },
    });
    expect([200, 201], `register failed: ${reg.status()} ${await reg.text()}`).toContain(
        reg.status(),
    );
    const auth = (await reg.json()) as { accessToken: string; workspaceId: string | null };
    // Registration does not create a workspace — create one explicitly so the
    // journey fixtures keep a real workspace id (the Docker workspace backend is frozen, so this
    // must be a direct_attach workspace; see helpers/workspace.ts).
    const workspaceId = await ensureWorkspace(request, auth.accessToken);
    return {
        authToken: auth.accessToken,
        workspaceId,
        headers: {
            Authorization: `Bearer ${auth.accessToken}`,
            "Content-Type": "application/json",
        },
    };
}

/**
 * The host lane imports an **instance-level** fake LLM profile
 * `{providerId:'openai', connectionKey:'default', model:'fake-openai'}`. Strict resolution
 * (`ConfigService.resolveLlmProfile`, decision #4) looks the connection up in the *profile's*
 * layer — for an instance profile that means **the consuming user's own USER-scoped**
 * connection — so every journey user needs its own READY `connectionKey='default'` row or
 * `POST /api/v1/sessions` answers `409 LLM_PROFILE_CONFLICT` (`tool-cards.spec.ts:173`).
 *
 * Idempotent: reuses an existing READY row, verifies a non-READY one, creates only when absent.
 */
export async function ensureUserDefaultConnection(
    request: APIRequestContext,
    ctx: JourneyContext,
): Promise<void> {
    const providerId = process.env.XIHE_E2E_DEFAULT_PROVIDER ?? "openai";
    const connectionKey = "default";
    const model = process.env.XIHE_E2E_FAKE_MODEL ?? "fake-openai";
    const fakeLlmPort = process.env.XIHE_FAKE_LLM_PORT ?? "12680";
    const list = await request.get(`${CP_URL}/api/v1/provider-connections`, {
        headers: ctx.headers,
    });
    expect(list.ok(), `list provider connections: ${list.status()} ${await list.text()}`).toBe(
        true,
    );
    const rows =
        (
            (await list.json()) as {
                connections?: Array<{
                    id: string;
                    providerId: string;
                    connectionKey: string;
                    status: string;
                }>;
            }
        ).connections ?? [];
    const existing = rows.find(
        (row) => row.providerId === providerId && row.connectionKey === connectionKey,
    );
    let connectionId = existing?.id;
    if (!connectionId) {
        const created = await request.post(`${CP_URL}/api/v1/provider-connections`, {
            headers: ctx.headers,
            data: {
                providerId,
                apiTypeId: "openai-chat-completions",
                apiTypeVersion: 1,
                apiKey: "sk-fake-openai-key",
                connectionKey,
                label: "e2e journey user default (fake LLM)",
                scope: "USER",
                modelDiscovery: "manual",
                // The imported instance profile carries `model: 'mock'` for the mock lane and
                // `model: 'fake-openai'` for the fake chain lane, so register both on the
                // connection (CP rejects `POST /sessions` with "Model is not registered under
                // this Connection" when the profile model is absent from `manualModels`).
                manualModels: Array.from(new Set([model, "mock"])),
                baseUrl: `http://127.0.0.1:${fakeLlmPort}/openai/v1`,
            },
        });
        expect(
            created.ok(),
            `create provider connection: ${created.status()} ${await created.text()}`,
        ).toBe(true);
        connectionId = ((await created.json()) as { id: string }).id;
    }
    if (existing === undefined || existing.status !== "READY") {
        const verified = await request.post(
            `${CP_URL}/api/v1/provider-connections/${connectionId}/verify`,
            { headers: ctx.headers },
        );
        expect(
            verified.ok(),
            `verify provider connection: ${verified.status()} ${await verified.text()}`,
        ).toBe(true);
        const body = (await verified.json()) as { connection?: { status?: string } };
        expect(
            body.connection?.status,
            `provider connection verify body: ${JSON.stringify(body)}`,
        ).toBe("READY");
    }

    // Root cause of the blocking modal: the workspace UI shows the
    // model-binding guide whenever the *user* has no explicit default model binding, even though
    // an instance-scope profile exists. Write the user-scope profile pointing at this connection so
    // the guide never opens (that is the root cause fix; a spec-side "close the dialog" fallback is
    // deliberately not used because it would mask a missing onboarding step).
    const profileWrite = await request.put(`${CP_URL}/api/v1/config/user/model-config`, {
        headers: ctx.headers,
        data: {
            profile: JSON.stringify({
                providerId,
                connectionKey,
                model,
            }),
        },
    });
    expect(
        profileWrite.status(),
        `user llm profile write: ${profileWrite.status()} ${await profileWrite.text()}`,
    ).toBe(200);
}

/** Resolve the server-created root path for API assertions; tests do not synthesize branch IDs. */
export async function getRootBranchId(
    request: APIRequestContext,
    sessionId: string,
    headers: Record<string, string>,
): Promise<string> {
    const response = await request.get(
        `${CP_URL}/api/v1/sessions/${encodeURIComponent(sessionId)}/branches`,
        { headers },
    );
    expect(
        response.ok(),
        `branch list ${response.status()}: ${await response.text()}`,
    ).toBeTruthy();
    const body = (await response.json()) as {
        items?: Array<{ branchId: string; parentBranchId: string | null }>;
    };
    const root = body.items?.find((branch) => branch.parentBranchId === null);
    if (!root?.branchId) throw new Error("Server did not return a root branch");
    return root.branchId;
}

// ── Agent workspace binding ─────────────────────────────────────────────────
// The Agent process owns exactly ONE MCP workspace context (`main.py`
// `_get_mcp_tools`: a different workspace raises "MCP workspace context cannot
// be reused across workspaces"). That is product design (LIF-2 single
// binding) — switching workspaces requires restarting the Agent process, as
// documented in the project AGENTS.md. Specs that chat from a workspace page
// call `ensureAgentWorkspaceBinding(<their workspace>)` before the first send
// so a full @host run can move between spec-local workspaces.
export const AGENT_PORT = Number(process.env.XIHE_AGENT_PORT || "12632");
export const CP_PORT = Number(process.env.XIHE_CP_PORT || "12631");
export const HOST_ROOT = path.resolve(
    process.cwd(),
    "../../.tmp/e2e-host",
    process.env.XIHE_E2E_RUN_ID ?? "unknown-run",
);
export const AGENT_DIR = path.resolve(process.cwd(), "../agent");
export const BINDING_STATE_FILE = path.join(HOST_ROOT, "agent-binding.json");
// Agent rebind readiness budget. Measured spawn -> llmReady=ready is
// ~8.7s (6.8-8.9s across 8 rebind logs, 2026-10-29) plus the 0.5s poll grain, so
// 30s keeps ~3x headroom. Terminal LLM states fail fast instead of burning the
// budget: waiting 180s for a state that will never turn ready was the single
// largest time sink of the first mock-full baseline run.
export const AGENT_READY_TIMEOUT_MS = Number(process.env.XIHE_E2E_AGENT_READY_TIMEOUT_MS ?? 30000);
export const AGENT_READY_POLL_INTERVAL_MS = 500;
export const TERMINAL_LLM_READY_STATES = new Set([
    "missing_credentials",
    "invalid_credentials",
    "model_unavailable",
]);

export function listeningPid(port: number): number | null {
    try {
        if (process.platform === "win32") {
            const out = execSync("netstat -ano -p tcp", { encoding: "utf8", windowsHide: true });
            const line = out
                .split(/\r?\n/)
                .find((entry) => entry.includes(`:${port} `) && entry.includes("LISTENING"));
            const pid = line?.trim().split(/\s+/).pop();
            return pid ? Number(pid) : null;
        }
        const out = execSync(`lsof -ti tcp:${port} -sTCP:LISTEN`, {
            encoding: "utf8",
            windowsHide: true,
        });
        return out.trim() ? Number(out.trim().split(/\s+/)[0]) : null;
    } catch {
        return null;
    }
}

export function killPidTree(pid: number): void {
    if (process.platform === "win32") {
        execSync(`taskkill /PID ${pid} /T /F`, { stdio: "ignore", windowsHide: true });
    } else {
        process.kill(pid, "SIGTERM");
    }
}

export async function agentHealthOk(): Promise<{ ok: boolean; llmReady: string }> {
    const controller = new AbortController(),
        timer = setTimeout(() => controller.abort(), 2000);
    try {
        const response = await fetch(`http://127.0.0.1:${AGENT_PORT}/internal/v1/agent/health`, {
            signal: controller.signal,
        });
        if (!response.ok) return { ok: false, llmReady: "unknown" };
        const body = (await response.json()) as { llmReady?: string };
        return { ok: true, llmReady: body.llmReady ?? "unknown" };
    } catch {
        return { ok: false, llmReady: "unknown" };
    } finally {
        clearTimeout(timer);
    }
}

/**
 * Assert the isolated Agent's own health endpoint reports
 * `llmReady=ready`. Readiness is a per-layer fact: this checks the Agent
 * directly, not the CP cache and not any Provider Connection.
 */
export async function assertAgentLlmReady(): Promise<void> {
    const health = await agentHealthOk();
    expect(
        health.ok && health.llmReady === "ready",
        `agent direct health llmReady=${health.llmReady} (ok=${health.ok})`,
    ).toBe(true);
}

export function readBindingWorkspace(): string | null {
    try {
        return (
            (JSON.parse(readFileSync(BINDING_STATE_FILE, "utf8")) as { workspaceId?: string })
                .workspaceId ?? null
        );
    } catch {
        return null;
    }
}

export function isDatabaseConnectionEnvKey(key: string): boolean {
    const databaseSegments =
        /^(?:PG[A-Z0-9]*|POSTGRES(?:QL)?[A-Z0-9]*|DATABASE[A-Z0-9]*|DATASOURCE[A-Z0-9]*|JDBC[A-Z0-9]*|DB[A-Z0-9]*|SQLALCHEMY[A-Z0-9]*|MYSQL[A-Z0-9]*|MARIADB[A-Z0-9]*|MONGO(?:DB)?[A-Z0-9]*|REDIS[A-Z0-9]*|ORACLE[A-Z0-9]*|MSSQL[A-Z0-9]*|SQLSERVER[A-Z0-9]*)$/i;
    return key.split("_").some((segment) => databaseSegments.test(segment));
}

export function isRunnerHostControlEnvKey(key: string): boolean {
    return key.startsWith("XIHE_E2E_HOST_CONTROL_");
}

/**
 * Restart the isolated Agent so its MCP context belongs to `workspaceId`.
 * No-op when the recorded binding already matches, or when the runner did not
 * inject `XIHE_E2E_AGENT_RESTART_ENV` (compose/dev stacks: one dedicated
 * workspace per process is then the caller's responsibility).
 */
