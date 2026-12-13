/**
 * task-12 C 组的 run/审批/事件夹具与证据落盘。
 *
 * <p>由 `team-c-group.spec.ts` 拆分而来。
 */
import { existsSync, readdirSync, readFileSync } from "node:fs";
import path from "node:path";
import { expect, test, type APIRequestContext } from "@playwright/test";
import {
    CP_URL,
    getRootBranchId,
    registerJourneyUser,
    waitForControlPlaneAgentReady,
} from "./journey";
import {
    createSessionWithPrincipal,
    ensureUserDefaultFakeConnection,
    provisionWorkspaceAgentPrincipal,
} from "./agent-principal";
import { seedUserGrant } from "./user-grants";
import { LONG_TIMEOUT_MS } from "../../timeouts";
import { HOST_ROOT, BUDGET, SECRETS, pollUntil, psql, psqlScalar } from "./team-c-env";
/* ─────────────────────────────────────────────────────────────────────────────
 * 夹具（只走真实 HTTP 口；psql 只用于读事实）
 * ──────────────────────────────────────────────────────────────────────────── */

export interface Fixture {
    authToken: string;
    workspaceId: string;
    headers: Record<string, string>;
    principalId: string;
}

export async function buildFixture(
    request: APIRequestContext,
    tag: string,
    actions: Array<"read" | "write"> = ["read"],
): Promise<Fixture> {
    const ctx = await registerJourneyUser(request, `team-c-${tag}`);
    const auth = { accessToken: ctx.authToken, workspaceId: ctx.workspaceId };
    const headers = { ...ctx.headers, "X-Workspace-Id": ctx.workspaceId };
    await ensureUserDefaultFakeConnection(request, auth);
    await waitForControlPlaneAgentReady(request, headers);
    const principalId = await provisionWorkspaceAgentPrincipal(request, auth, {
        name: `TeamC${tag}${Date.now().toString(36)}`,
        actions,
        systemPrompt:
            "You are the task-12 C group fixture agent. Call exactly the tool you are asked for.",
    });
    SECRETS.push(ctx.authToken);
    return { authToken: ctx.authToken, workspaceId: ctx.workspaceId, headers, principalId };
}

/**
 * B5 needs a real `spawn_agent`: the principal must carry SPAWN_AGENT, the *operator* needs the
 * same ceiling (principal cap ⊆ operator union), and the session freezes the snapshot at creation
 * (the delegation walkthrough spec:286-327 is the proven recipe; this is its minimal form).
 */
export async function buildSpawnFixture(request: APIRequestContext): Promise<Fixture> {
    const ctx = await registerJourneyUser(request, "team-c-b5");
    const auth = { accessToken: ctx.authToken, workspaceId: ctx.workspaceId };
    const headers = { ...ctx.headers, "X-Workspace-Id": ctx.workspaceId };
    await ensureUserDefaultFakeConnection(request, auth);
    await waitForControlPlaneAgentReady(request, headers);
    const me = await request.get(`${CP_URL}/api/v1/auth/me`, { headers });
    expect(me.ok(), await me.text()).toBeTruthy();
    const { id: userId } = (await me.json()) as { id: string };
    // The operator's own ceiling must include SPAWN_AGENT: the workspace cap is checked as
    // `cap ⊆ principal atoms` AND `cap ⊆ actor atoms` (same recipe:286-310).
    seedUserGrant(userId, ctx.workspaceId, [{ actionClass: "SPAWN_AGENT", resource: "*" }]);
    const principalId = await provisionWorkspaceAgentPrincipal(request, auth, {
        name: `TeamCSpawn${Date.now().toString(36)}`,
        actions: ["read"],
        systemPrompt:
            "You are the task-12 B5 fixture agent. When asked to spawn, call spawn_agent exactly once.",
    });
    const grantSpawnAtom = () =>
        psql(
            `INSERT INTO grants (id, granter_type, granter_id, subject_type, subject_id, permissions, source, scope_type, scope_id, read_state, created_at) ` +
                `SELECT gen_random_uuid(), 'user', '${userId}', 'agent_principal', '${principalId}', ` +
                `jsonb_build_array(jsonb_build_object('actionClass','SPAWN_AGENT','resource','*')), ` +
                `'role', 'instance', NULL, 'read', now() ON CONFLICT DO NOTHING`,
        );
    // The bind happened inside the helper with read-only permissions, so the SPAWN_AGENT atom must
    // exist on the principal BEFORE the cap is widened (same recipe:288-321). Seed, widen, re-seed.
    grantSpawnAtom();
    const widened = await request.put(
        `${CP_URL}/api/v1/workspaces/${ctx.workspaceId}/agents/${principalId}`,
        {
            headers,
            data: {
                permissions: [
                    { actionClass: "read", resource: "*" },
                    { actionClass: "SPAWN_AGENT", resource: "*" },
                ],
            },
        },
    );
    expect(widened.status(), await widened.text()).toBe(200);
    grantSpawnAtom();
    await request.patch(`${CP_URL}/api/v1/agent-principals/${principalId}`, {
        headers,
        data: { delegationPolicy: { maxCount: 2, maxDepth: 2 } },
    });
    SECRETS.push(ctx.authToken);
    return { authToken: ctx.authToken, workspaceId: ctx.workspaceId, headers, principalId };
}

export interface Session {
    sessionId: string;
    branchId: string;
}

export async function newSession(
    request: APIRequestContext,
    fx: Fixture,
    title: string,
): Promise<Session> {
    const sessionId = await createSessionWithPrincipal(
        request,
        { accessToken: fx.authToken, workspaceId: fx.workspaceId },
        { principalId: fx.principalId, title, workspaceId: fx.workspaceId },
    );
    const branchId = await getRootBranchId(request, sessionId, fx.headers);
    return { sessionId, branchId };
}

/**
 * 打开 SSE 订阅并持续抽干（POST /api/v1/chat 的前置门：无 emitter ⇒ 409 SSE_SUBSCRIPTION_REQUIRED）。
 * **必须等响应头到达**再发 chat：此前立即返回，C2 的 pending 提交抢在注册前拿到 409（2026-11-22 首跑实测）。
 */
export async function openSse(
    fx: Fixture,
    sessionId: string,
): Promise<{ close: () => void; text: () => string }> {
    const controller = new AbortController();
    let buffer = "";
    const response = await fetch(
        `${CP_URL}/api/v1/events?sessionId=${encodeURIComponent(sessionId)}`,
        {
            headers: { Authorization: `Bearer ${fx.authToken}`, Accept: "text/event-stream" },
            signal: controller.signal,
        },
    );
    if (response.status !== 200) {
        throw new Error(`SSE subscribe failed: HTTP ${response.status}`);
    }
    void (async () => {
        try {
            const reader = response.body?.getReader();
            if (!reader) return;
            const decoder = new TextDecoder();
            for (;;) {
                const { done, value } = await reader.read();
                if (done) break;
                buffer += decoder.decode(value, { stream: true });
            }
        } catch {
            // disposer abort
        }
    })();
    return { close: () => controller.abort(), text: () => buffer };
}

export interface ChatAdmission {
    status: number;
    runId: string;
    text: string;
}

export async function submitChat(
    request: APIRequestContext,
    fx: Fixture,
    session: Session,
    content: string,
): Promise<ChatAdmission> {
    let status = 0;
    let text = "";
    for (let attempt = 0; attempt < 5; attempt += 1) {
        const response = await request.post(`${CP_URL}/api/v1/chat`, {
            headers: { ...fx.headers, "Idempotency-Key": `team-c-${Date.now()}-${Math.random()}` },
            data: {
                sessionId: session.sessionId,
                branchId: session.branchId,
                content,
                toolMode: "workspace",
            },
            timeout: LONG_TIMEOUT_MS,
        });
        status = response.status();
        text = await response.text();
        // CP's emitter registration is asynchronous even after the SSE headers; bounded retry only.
        if (status === 409 && text.includes("SSE_SUBSCRIPTION_REQUIRED")) {
            await new Promise((resolve) => setTimeout(resolve, 400));
            continue;
        }
        break;
    }
    let runId = "";
    try {
        const body = JSON.parse(text) as { runId?: string; id?: string };
        runId = body.runId ?? body.id ?? "";
    } catch {
        runId = "";
    }
    return { status, runId, text };
}

export async function waitPendingQuestion(runId: string) {
    return pollUntil(
        () =>
            psql(
                `SELECT id, state, coalesce(answer,''), coalesce(expires_at::text,'') ` +
                    `FROM user_questions WHERE run_id = '${runId}' ORDER BY created_at`,
            ),
        (rows) => rows.length >= 1 && rows[0][1] === "pending",
        BUDGET.wait,
    );
}

export function runStatus(runId: string): string {
    return psqlScalar(
        `SELECT status || '|' || coalesce(error_code,'<null>') FROM chat_runs WHERE id = '${runId}'`,
    );
}

/** 读 CP 日志是否出现 `No active transaction`。 */
export function scanD1836(): { hits: number; lines: string[] } {
    const logsDir = path.join(HOST_ROOT, "logs");
    if (!existsSync(logsDir)) return { hits: 0, lines: [] };
    const lines: string[] = [];
    for (const entry of readdirSync(logsDir)) {
        if (!entry.endsWith(".log")) continue;
        const file = path.join(logsDir, entry);
        for (const line of readFileSync(file, "utf8").split(/\r?\n/)) {
            if (/No active transaction/.test(line)) lines.push(`${entry}: ${line.slice(0, 300)}`);
        }
    }
    return { hits: lines.length, lines };
}

/** 读 CP 日志（runner 把每个服务的 stdout/stderr 落在 HOST_ROOT/logs/*.log）。 */
export function scanCpLogs(pattern: RegExp): { hits: number; lines: string[] } {
    const logsDir = path.join(HOST_ROOT, "logs");
    if (!existsSync(logsDir)) return { hits: 0, lines: [] };
    const lines: string[] = [];
    for (const entry of readdirSync(logsDir)) {
        if (!entry.endsWith(".log")) continue;
        const file = path.join(logsDir, entry);
        for (const line of readFileSync(file, "utf8").split(/\r?\n/)) {
            if (pattern.test(line)) lines.push(`${entry}: ${line.slice(0, 400)}`);
        }
    }
    return { hits: lines.length, lines };
}

/* ─────────────────────────────────────────────────────────────────────────────
 * C3：runner-owned Agent 故障注入（runner 只在 C 组一次性栈上暴露）
 * ──────────────────────────────────────────────────────────────────────────── */

export const HOST_CONTROL_URL = process.env.XIHE_E2E_HOST_CONTROL_URL ?? "";
export const HOST_CONTROL_TOKEN = process.env.XIHE_E2E_HOST_CONTROL_TOKEN ?? "";
export const RESPOND_TARGET = "/internal/v1/agent/user-question/respond";

export async function agentFault(
    action: "arm" | "disarm",
): Promise<{ ok: boolean; status: number; body: unknown }> {
    if (!HOST_CONTROL_URL || !HOST_CONTROL_TOKEN) {
        return { ok: false, status: 0, body: "host control is not exposed by the runner" };
    }
    const response = await fetch(`${HOST_CONTROL_URL}/agent-fault`, {
        method: "POST",
        headers: {
            Authorization: `Bearer ${HOST_CONTROL_TOKEN}`,
            "Content-Type": "application/json",
        },
        body: JSON.stringify(action === "arm" ? { action, target: RESPOND_TARGET } : { action }),
        signal: AbortSignal.timeout(10_000),
    });
    const text = await response.text();
    let body: unknown = text;
    try {
        body = JSON.parse(text);
    } catch {
        body = text;
    }
    return {
        ok:
            response.ok && action === "arm"
                ? Boolean((body as { armed?: boolean }).armed)
                : response.ok,
        status: response.status,
        body,
    };
}

/* ─────────────────────────────────────────────────────────────────────────────
 * 用例
 * ──────────────────────────────────────────────────────────────────────────── */

test.describe.configure({ mode: "serial", retries: 0, timeout: BUDGET.test });
