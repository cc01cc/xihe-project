/**
 * journey 夹具的 Agent/工作区绑定与真链路连接准备。
 *
 * <p>由 `journey.ts` 拆分而来。
 */
import { spawn } from "node:child_process";
import { closeSync, mkdirSync, openSync, writeFileSync } from "node:fs";
import path from "node:path";
import { expect, type Page } from "@playwright/test";
import {
    CP_URL,
    type JourneyContext,
    AGENT_PORT,
    CP_PORT,
    HOST_ROOT,
    AGENT_DIR,
    BINDING_STATE_FILE,
    AGENT_READY_TIMEOUT_MS,
    AGENT_READY_POLL_INTERVAL_MS,
    TERMINAL_LLM_READY_STATES,
    listeningPid,
    killPidTree,
    agentHealthOk,
    readBindingWorkspace,
    isDatabaseConnectionEnvKey,
    isRunnerHostControlEnvKey,
} from "./journey-core";

export async function ensureAgentWorkspaceBinding(workspaceId: string): Promise<void> {
    if (!workspaceId) return;
    const rawContract = process.env.XIHE_E2E_AGENT_RESTART_ENV;
    if (!rawContract) {
        console.warn(
            "[journey] ensureAgentWorkspaceBinding skipped: no XIHE_E2E_AGENT_RESTART_ENV (not launched via scripts/e2e-host.mjs); the Agent must stay bound to one workspace",
        );
        return;
    }
    const contract = JSON.parse(rawContract) as Record<string, string> & { disabled?: string };
    if (contract.disabled) {
        console.warn(
            `[journey] ensureAgentWorkspaceBinding disabled (${contract.disabled}); single-workspace behavior unchanged`,
        );
        return;
    }
    if (readBindingWorkspace() === workspaceId) return;

    const previousPid = listeningPid(AGENT_PORT);
    if (previousPid !== null) {
        killPidTree(previousPid);
        await expect
            .poll(async () => (await agentHealthOk()).ok, {
                message: "Agent must stop answering before the workspace rebind restart",
                timeout: 20000, // timeout-exempt: long（agent 停机切换轮询）
                intervals: [500, 1000, 2000],
            })
            .toBe(false);
    }

    const restartEnv = Object.fromEntries(
        Object.entries({
            ...process.env,
            XIHE_ENV: "dev",
            XIHE_AGENT_PORT: String(AGENT_PORT),
            XIHE_CP_URL: `http://127.0.0.1:${CP_PORT}`,
            // The Agent reads exactly one inbound credential (service_token.py:25);
            // the retired shared service token was never read here.
            XIHE_AGENT_API_TOKEN: process.env.XIHE_AGENT_API_TOKEN ?? "",
            XIHE_E2E_RUN_ID: process.env.XIHE_E2E_RUN_ID ?? "",
            XIHE_LOG_DIR: path.join(HOST_ROOT, "logs"),
            XIHE_LOAD_DOTENV: "0",
            ...contract,
        }).filter(
            ([key, value]) =>
                value !== undefined &&
                !isDatabaseConnectionEnvKey(key) &&
                !isRunnerHostControlEnvKey(key),
        ),
    ) as Record<string, string>;
    if (Object.keys(restartEnv).some(isDatabaseConnectionEnvKey)) {
        throw new Error("Agent restart environment contains database connection configuration");
    }
    const hasRunnerHostControlEnv = Object.keys(restartEnv).some(isRunnerHostControlEnvKey);
    if (hasRunnerHostControlEnv) {
        throw new Error("Agent restart environment contains runner host-control configuration");
    }
    console.log(
        "[journey] Agent restart database connection env present=false; runner host-control env present=false",
    );

    const logFile = path.join(HOST_ROOT, "logs", `agent-rebind-${Date.now()}.log`);
    mkdirSync(path.dirname(logFile), { recursive: true });
    const fd = openSync(logFile, "a");
    try {
        const child = spawn(
            process.platform === "win32" ? "uv.exe" : "uv",
            ["run", "python", "-m", "xihe_agent.main"],
            {
                cwd: AGENT_DIR,
                detached: true,
                windowsHide: true,
                stdio: ["ignore", fd, fd],
                env: restartEnv,
            },
        );
        child.unref();
    } finally {
        closeSync(fd);
    }
    console.log(`[journey] Agent restarted for workspace ${workspaceId} (log: ${logFile})`);

    const deadline = Date.now() + AGENT_READY_TIMEOUT_MS;
    const readyStartedAt = Date.now();
    let lastState = "not ready";
    while (Date.now() < deadline) {
        const health = await agentHealthOk();
        if (health.ok && health.llmReady === "ready") {
            const waitedMs = Date.now() - readyStartedAt;
            if (waitedMs > 3000) {
                // Expose the real agent-ready budget under batch load so the
                // timeout can be tuned from measurements instead of guesses.
                console.log(
                    `[journey] agent-ready waited ${waitedMs}ms (workspace ${workspaceId}, log ${logFile})`,
                );
            }
            writeFileSync(
                BINDING_STATE_FILE,
                JSON.stringify({ workspaceId, restartedAt: new Date().toISOString() }, null, 2),
            );
            return;
        }
        if (health.ok && TERMINAL_LLM_READY_STATES.has(health.llmReady)) {
            // Fail-fast: a terminal LLM readiness state never turns ready
            // by waiting. Surface the cause (provider connection / credential
            // resolution) immediately instead of burning the whole budget.
            throw new Error(
                `Agent LLM readiness is terminal after rebind: llmReady=${health.llmReady}. ` +
                    "Check the bound provider connection and credential resolution for this " +
                    "workspace before rerunning the E2E lane (BL-143 fail-fast).",
            );
        }
        lastState = health.ok ? `llmReady=${health.llmReady}` : "health unreachable";
        await new Promise((resolve) => setTimeout(resolve, AGENT_READY_POLL_INTERVAL_MS));
    }
    throw new Error(
        `Agent did not become ready within ${AGENT_READY_TIMEOUT_MS}ms ` +
            `(waited ${Date.now() - readyStartedAt}ms, last state: ${lastState}, agent log: ${logFile}); ` +
            "override with XIHE_E2E_AGENT_READY_TIMEOUT_MS for cold starts",
    );
}

/** Seed localStorage with auth/workspace so the SPA boots straight into the workspace. */
export function seedPage(page: Page, ctx: JourneyContext): void {
    page.addInitScript((t) => localStorage.setItem("xihe-token", t), ctx.authToken);
    page.addInitScript(
        (raw) => localStorage.setItem("xihe-user", raw),
        JSON.stringify({ workspaceId: ctx.workspaceId }),
    );
    page.addInitScript((ws) => localStorage.setItem("xihe-workspace", JSON.stringify(ws)), {
        id: ctx.workspaceId,
        name: "Default Workspace",
    });
}

/**
 * Real-lane connection identity injected by `scripts/e2e-host.mjs` into
 * the node test process only. The key never reaches the browser context — every
 * credential-bearing request below runs through Playwright's APIRequestContext.
 */
export interface RealLaneConnectionConfig {
    apiKey: string;
    provider: string;
    apiTypeId: string;
    apiTypeVersion: number;
    baseUrl: string;
    model: string;
}

export function realLaneConnectionConfig(): RealLaneConnectionConfig | null {
    const apiKey = process.env.XIHE_E2E_REAL_KEY;
    if (!apiKey) return null;
    return {
        apiKey,
        provider: process.env.XIHE_E2E_REAL_PROVIDER ?? "xiaomi",
        apiTypeId: process.env.XIHE_E2E_REAL_API_TYPE_ID ?? "openai-responses",
        apiTypeVersion: Number(process.env.XIHE_E2E_REAL_API_TYPE_VERSION ?? "1"),
        baseUrl: process.env.XIHE_E2E_REAL_BASE_URL ?? "https://api.xiaomimimo.com/v1",
        model: process.env.XIHE_E2E_REAL_MODEL ?? "mimo-v2.6-flash",
    };
}

export type ConnectionView = {
    id: string;
    providerId: string;
    revision: number;
    enabled: boolean;
    status: string;
    operation?: string;
    manualModels?: string[];
};

/**
 * The real lane starts no fake-LLM fixture, so the mock branch below
 * cannot bind a reachable endpoint. A real connection with manual model
 * discovery verifies READY without a network call
 * (ProviderConnectionService.verify: manual + manualModels → READY), and the
 * node-side APIRequestContext keeps the real key out of the page context.
 */
export async function ensureRealChatBinding(
    page: Page,
    sessionId: string,
    cfg: RealLaneConnectionConfig,
): Promise<void> {
    const token = await page.evaluate(() => localStorage.getItem("xihe-token") ?? "");
    if (!token) {
        throw new Error("BL-148: real chat binding needs an authenticated page (no xihe-token)");
    }
    const api = page.context().request;
    const headers = { Authorization: `Bearer ${token}`, "Content-Type": "application/json" };

    const sessionResponse = await api.get(`${CP_URL}/api/v1/sessions/${sessionId}`, { headers });
    if (!sessionResponse.ok()) {
        throw new Error(`BL-148: read session failed ${sessionResponse.status()}`);
    }
    const session = (await sessionResponse.json()) as {
        providerConnectionId?: string | null;
        modelName?: string | null;
    };
    const modelName = session.modelName || cfg.model;

    const listResponse = await api.get(`${CP_URL}/api/v1/provider-connections`, { headers });
    if (!listResponse.ok()) {
        throw new Error(`BL-148: list provider connections failed ${listResponse.status()}`);
    }
    const connections =
        ((await listResponse.json()) as { connections?: ConnectionView[] }).connections ?? [];
    let connection: ConnectionView | undefined;
    if (session.providerConnectionId) {
        connection = connections.find((item) => item.id === session.providerConnectionId);
        if (!connection) {
            throw new Error(
                `BL-148: bound connection ${session.providerConnectionId} is not visible`,
            );
        }
        if (connection.status !== "READY") {
            throw new Error(`BL-148: bound connection not READY (${connection.status})`);
        }
    } else {
        connection = connections.find(
            (item) => item.enabled && item.status === "READY" && item.operation === "chat",
        );
    }

    if (!connection) {
        const created = await api.post(`${CP_URL}/api/v1/provider-connections`, {
            headers,
            data: {
                providerId: cfg.provider,
                apiTypeId: cfg.apiTypeId,
                apiTypeVersion: cfg.apiTypeVersion,
                apiKey: cfg.apiKey,
                connectionKey: "e2e-real-chat",
                label: "E2E real chat",
                scope: "USER",
                modelDiscovery: "manual",
                manualModels: [modelName],
                baseUrl: cfg.baseUrl,
            },
        });
        if (!created.ok()) {
            throw new Error(`BL-148: create provider connection failed ${created.status()}`);
        }
        const createdBody = (await created.json()) as ConnectionView;
        const verifiedResponse = await api.post(
            `${CP_URL}/api/v1/provider-connections/${createdBody.id}/verify`,
            { headers },
        );
        if (!verifiedResponse.ok()) {
            throw new Error(
                `BL-148: verify provider connection failed ${verifiedResponse.status()}`,
            );
        }
        connection = ((await verifiedResponse.json()) as { connection: ConnectionView }).connection;
        if (connection.status !== "READY") {
            throw new Error(`BL-148: provider connection not READY (${connection.status})`);
        }
    }

    if (!(connection.manualModels ?? []).includes(modelName)) {
        const patched = await api.patch(`${CP_URL}/api/v1/provider-connections/${connection.id}`, {
            headers,
            data: {
                manualModels: [...(connection.manualModels ?? []), modelName],
                expectedRevision: connection.revision,
            },
        });
        if (!patched.ok()) {
            throw new Error(`BL-148: append model failed ${patched.status()}`);
        }
        connection = (await patched.json()) as ConnectionView;
    }

    const bound = await api.patch(`${CP_URL}/api/v1/sessions/${sessionId}`, {
        headers,
        data: {
            providerConnectionId: connection.id,
            modelProvider: cfg.provider,
            modelName,
            connectionRevision: connection.revision,
        },
    });
    if (!bound.ok()) {
        throw new Error(`BL-148: bind session failed ${bound.status()}`);
    }
}

/**
 * Chat admission requires an explicit Session binding — a visible
 * READY chat connection at the pinned revision plus the template pin triple.
 * Specs written before the API-native runtime created raw Sessions, so the
 * send path binds the active session first. Idempotent: a bound session is
 * left untouched, and the fixture connection is created once per workspace.
 */
