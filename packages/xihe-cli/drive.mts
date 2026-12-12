#!/usr/bin/env node
/**
 * `drive`: one command for「建会话 → 发消息 → 等终态」, answering with a machine-readable
 * receipt. `chat send` and `events tail` each cover half the flow; both downstream consumers
 * (webui self-review, non-interactive agent runs) need the whole verb with a deterministic
 * terminal state.
 *
 * Contract: reuses `SCHEMA_VERSION` / `VERDICTS` / `CODES` / `createReceipt` verbatim and
 * keeps the fake-green rule — `verdict=pass` requires a positive `executed.events`, and a
 * timeout is error, never pass. The gate name stays outside `GATES` on purpose, so
 * `validateDriveReceipt` calls the shared validator and then subtracts exactly one problem,
 * and only when `r.gate === 'drive-chat'` and the text matches /^未知门 /. That string
 * coupling is the price; a negative case pins it.
 *
 * The receipt directory is separate from the gate batches for the same reason: a gate
 * summarizer reading an unknown gate would mark the whole batch ERROR. Terminal-state
 * semantics: spec/session/chat-run-operation.md.
 *
 * Flow (each step is a CP precondition, in this order): login → resolve the session binding
 * (READY chat connection + published api-request-template, else 409 API_TYPE_REBIND_REQUIRED)
 * → create session + root branch → open SSE and wait for `connected` (POST /chat answers 409
 * SSE_SUBSCRIPTION_REQUIRED while no emitter is registered) → POST /chat and poll
 * GET /api/v1/chat/runs/{runId} to a terminal state → close the stream, settle the event
 * count, delete the session unless `--keep-session`, emit the receipt.
 *
 * Exit codes: 0 = pass; 1 = fail/error (the receipt `verdict` separates them); 2 = usage.
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { CODES, VERDICTS, createReceipt, validateReceipt } from '../../packages/xhkit/src/lib/gate-receipt.mts';
import { CliError, login, parseOptions } from './provider.mts';
import { bindingRequestBody, resolveSessionBinding } from './session-binding.mjs';

const projectRoot = fileURLToPath(new URL('../../', import.meta.url));

/** drive receipt 的 gate 名。**故意**不在 `GATES` 里 —— 它不是门。 */
export const DRIVE_GATE = 'drive-chat';

/**
 * gate receipts 之外**唯一**允许的落点。挪动它会 poison 门批次（见文件头）。
 * @returns {string} 绝对路径
 */
export function driveReceiptDir(root = projectRoot) {
    return path.join(root, '.tmp', 'xh', 'receipts', 'drive');
}

const DEFAULT_TIMEOUT_SECONDS = 180;
const MAX_TIMEOUT_SECONDS = 3600;
const POLL_INTERVAL_MS = 500;
const SSE_CONNECT_TIMEOUT_MS = 10_000;
const SSE_BUFFER_LIMIT = 256 * 1024;
/** 终态之后再看多久事件（事件可能比 run 状态晚到一帧）。0 事件时用满，有事件立刻退出。 */
const SETTLE_MS = 1_000;
/** 事件名样本上限：receipt 要能读，不能把整条流倒进去。 */
const MAX_EVENT_SAMPLES = 40;

// ChatRunRepository：active = accepted/queued/running/streaming/awaiting_approval/dispatching，
// terminal = 下面这五个（与 xihe-cli/verify.mjs:22 同一口径；那边未导出，故此处重复常量 ——
// 权威定义在 CP 侧，两处都只是读它）。
const TERMINAL_STATUSES = new Set(['succeeded', 'failed', 'partial', 'ambiguous', 'cancelled']);
const TERMINAL_SUCCESS = 'succeeded';

/** 共享校验器「未知门」那一类问题的文案形态。白名单只减这一种，且只在 gate === DRIVE_GATE 时减。 */
const UNKNOWN_GATE_PROBLEM = /^未知门 /;

function usageError(message) {
    // 4th arg absent: INVALID_ARGUMENT maps to exit 2 (provider.mjs#exitCodeFor).
    return new CliError('INVALID_ARGUMENT', message);
}

function positiveSeconds(raw, fallback) {
    if (raw === undefined) return fallback;
    if (!/^\d{1,4}$/.test(String(raw))) {
        throw usageError('--timeout must be an integer number of seconds.');
    }
    const value = Number(raw);
    if (value < 1 || value > MAX_TIMEOUT_SECONDS) {
        throw usageError(`--timeout must be between 1 and ${MAX_TIMEOUT_SECONDS} seconds.`);
    }
    return value;
}

// ── SessionCreateRequest.required=[agentPrincipalId] ──────────────────────────────
// CP authority (read-only cross-check, product code untouched): createAgentSession without a
// principal ⇒ 400 INVALID_REQUEST "agentPrincipalId is required"; resolveCapFor →
// requireActiveWorkspaceBinding:
//   未绑定 ⇒ 403 FORBIDDEN "Agent principal holds no role binding for this Workspace"
//   已停用 ⇒ 409 AGENT_PRINCIPAL_DISABLED；不存在 ⇒ 404 AGENT_PRINCIPAL_NOT_FOUND。
// drive 只做「显式指定 or 只读发现」并把 CP 的拒绝翻译成可读原因；绝不伪造 id、绝不自动建 principal。

/** OpenAPI SessionCreateRequest.agentPrincipalId 是 format:uuid；用法层先拦非法形状（exit 2）。 */
const UUID_SHAPE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** 绑定/主体类拒绝 ⇒ 人话处置指引。码名以 CP 为准，这里只补「下一步做什么」。 */
function principalRejectionHint(code) {
    switch (code) {
        case 'FORBIDDEN':
        case 'WORKSPACE_FORBIDDEN':
            return 'principal 未绑定到该 workspace：先 PUT /api/v1/workspaces/<wsId>/agents/<principalId>（UI：工作区 → Agents → 绑定），或换一个已绑定的 --principal';
        case 'AGENT_PRINCIPAL_DISABLED':
            return 'principal 已停用：换一个可用 principal，或由管理员恢复后再跑';
        case 'AGENT_PRINCIPAL_NOT_FOUND':
            return 'principal 不存在或不可见：用 xihe agent list 核对 id（注意 workspace door）';
        default:
            return null;
    }
}

/**
 * 只读发现一个「当前 workspace 可用」的 principal。**只 GET，不创建**。
 *
 * <p>首选 GET /api/v1/workspaces/{wsId}/agents —— 它是唯一带 bound/disabled 旗标的读面
 * （WorkspaceAgentView），bound=true 才等价于 CP 建会话时的 requireActiveWorkspaceBinding；
 * owned-but-unbound 行（bound:false）必须跳过，否则第一步就撞 403。该面不可读（非 200）时
 * 回落 GET /api/v1/agent-principals?workspaceId=…（reach ∪ owned，无 bound 旗标）：跳过
 * disabledAt 非空行后取首个，绑定与否交给 CP 在建会话时判定（403 会带可读原因回来）。</p>
 *
 * @returns {Promise<{principalId: string, source: string}|{error: {code: string, message: string}}>}
 */
export async function discoverDrivePrincipal({ client, workspaceId }: any) {
    const wsFace = await client.call('GET', `/api/v1/workspaces/${encodeURIComponent(workspaceId)}/agents`);
    if (wsFace.status === 200 && Array.isArray(wsFace.body?.agents)) {
        const usable = wsFace.body.agents.find((row) => row && typeof row.principalId === 'string'
            && row.principalId !== '' && row.bound === true && row.disabled !== true);
        if (usable) return { principalId: usable.principalId, source: 'discovered:workspace-agents' };
        return {
            error: {
                code: 'PRINCIPAL_NONE_BOUND',
                message: `workspace ${workspaceId} 没有已绑定且可用的 agent principal（列表 ${wsFace.body.agents.length} 行，bound=false 的 owned 行不能建会话）。`
                    + '先绑定（PUT /api/v1/workspaces/<wsId>/agents/<principalId>）或用 --principal <id> 显式指定。',
            },
        };
    }
    const listFace = await client.call('GET', `/api/v1/agent-principals?workspaceId=${encodeURIComponent(workspaceId)}`);
    if (listFace.status === 200 && Array.isArray(listFace.body?.principals)) {
        const usable = listFace.body.principals.find((row) => row && typeof row.principalId === 'string'
            && row.principalId !== '' && (row.disabledAt === undefined || row.disabledAt === null));
        if (usable) return { principalId: usable.principalId, source: 'discovered:agent-principals' };
        return {
            error: {
                code: 'PRINCIPAL_DISCOVERY_EMPTY',
                message: `GET /api/v1/agent-principals?workspaceId=${workspaceId} 没有可用行（空列表或全部已停用）。`
                    + '先创建/绑定 agent principal，或用 --principal <id> 显式指定。',
            },
        };
    }
    const hint = principalRejectionHint(listFace.code);
    return {
        error: {
            code: 'PRINCIPAL_DISCOVERY_FAILED',
            message: `principal 只读发现失败（workspace-agents HTTP ${wsFace.status}${wsFace.code ? ` ${wsFace.code}` : ''}；`
                + `agent-principals HTTP ${listFace.status}${listFace.code ? ` ${listFace.code}` : ''}）`
                + `${listFace.detail ? `：${listFace.detail}` : ''}${hint ? `。${hint}` : ''}`,
        },
    };
}

/** 与 run-agent-e2e/verify 同形的瘦客户端：HTTP 失败变成**数据**而不是异常（判据要落进 receipt）。 */
function createClient({ apiBase, fetchImpl, token, workspaceId }: any) {
    return {
        async call(method, pathname, { body, timeoutMs = 10_000 }: any = {}) {
            const headers = { Authorization: `Bearer ${token}` };
            if (workspaceId) headers['X-Workspace-Id'] = workspaceId;
            if (body !== undefined) headers['Content-Type'] = 'application/json';
            let response;
            try {
                response = await fetchImpl(`${apiBase}${pathname}`, {
                    method,
                    headers,
                    body: body === undefined ? undefined : JSON.stringify(body),
                    signal: AbortSignal.timeout(timeoutMs),
                });
            } catch (error) {
                const aborted = error?.name === 'AbortError' || error?.name === 'TimeoutError';
                return { status: 0, body: null, code: aborted ? 'REQUEST_TIMEOUT' : 'CONNECTION_FAILED', detail: null };
            }
            let text = '';
            try { text = await response.text(); } catch { /* 状态码已经带结论 */ }
            let parsed = null;
            if (text.trim() !== '') {
                try { parsed = JSON.parse(text); } catch { parsed = null; }
            }
            return {
                status: response.status,
                body: parsed,
                code: typeof parsed?.code === 'string' && /^[A-Z0-9_]{1,80}$/.test(parsed.code) ? parsed.code : null,
                // RFC 9457 problem detail（有界快照）——绑定校验失败时 receipt 要能给出可读原因。
                detail: typeof parsed?.detail === 'string' ? parsed.detail.slice(0, 200) : null,
            };
        },
    };
}

/**
 * 开一条会话 SSE 并持续计数。
 *
 * <p>必须**持续读**（而不是只读到 `connected` 就撒手）：不读则背压让后续帧堆在 TCP 里，
 * 「事件数」会系统性偏小 —— 而事件数正是本命令的假绿判据。</p>
 *
 * @returns {Promise<{connected: boolean, reason: string|null,
 *                    stop: () => Promise<number>, snapshot: () => {frames: number, names: string[]}}>}
 */
async function openEventStream({
    apiBase, fetchImpl, token, workspaceId, sessionId, sleep,
    connectTimeoutMs = SSE_CONNECT_TIMEOUT_MS, now = Date.now,
}: any) {
    const controller = new AbortController();
    const headers = { Authorization: `Bearer ${token}`, Accept: 'text/event-stream' };
    if (workspaceId) headers['X-Workspace-Id'] = workspaceId;
    let response;
    try {
        response = await fetchImpl(
            `${apiBase}/api/v1/events?sessionId=${encodeURIComponent(sessionId)}`,
            { headers, signal: controller.signal },
        );
    } catch (error) {
        const aborted = error?.name === 'AbortError' || error?.name === 'TimeoutError';
        return {
            connected: false,
            reason: aborted ? 'SSE_CONNECT_TIMEOUT' : 'SSE_CONNECT_FAILED',
            stop: async () => 0,
            snapshot: () => ({ frames: 0, names: [] }),
        };
    }
    if (!response.ok || !response.body) {
        try { controller.abort(); } catch { /* 已关 */ }
        return {
            connected: false,
            reason: `SSE_HTTP_${response.status}`,
            stop: async () => 0,
            snapshot: () => ({ frames: 0, names: [] }),
        };
    }

    const state = { frames: 0, names: [], connected: false };
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    let eventName = null;
    let dataLines = [];
    const dispatch = () => {
        if (dataLines.length === 0 && eventName === null) return;
        const name = eventName ?? 'message';
        if (name === 'connected') {
            // CP 连上时先发一条合成事件（ChatController.java:506）：它证明「流开了」，
            // 不证明「run 干了活」，故不计入事件数。
            state.connected = true;
        } else {
            state.frames += 1;
            if (state.names.length < MAX_EVENT_SAMPLES) state.names.push(name);
        }
        eventName = null;
        dataLines = [];
    };
    const feed = (line) => {
        if (line.startsWith(':')) return; // heartbeat 注释行
        if (line === '') { dispatch(); return; }
        const colon = line.indexOf(':');
        const field = colon === -1 ? line : line.slice(0, colon);
        let value = colon === -1 ? '' : line.slice(colon + 1);
        if (value.startsWith(' ')) value = value.slice(1);
        if (field === 'event') eventName = value;
        else if (field === 'data') dataLines.push(value);
    };

    const pump = (async () => {
        try {
            for (;;) {
                const { done, value } = await reader.read();
                if (done) break;
                buffer += decoder.decode(value, { stream: true });
                const lines = buffer.split('\n');
                buffer = lines.pop() ?? '';
                for (const raw of lines) feed(raw.endsWith('\r') ? raw.slice(0, -1) : raw);
                if (buffer.length > SSE_BUFFER_LIMIT) buffer = '';
            }
            if (buffer !== '') feed(buffer);
            dispatch();
        } catch { /* abort/关闭：设计内退出 */ }
    })();
    pump.catch(() => {});

    // 等 connected（或超时）：判据是「读到 connected 事件」，不是固定 sleep。
    const deadline = now() + connectTimeoutMs;
    while (!state.connected && now() < deadline) {
        await sleep(50);
    }
    return {
        connected: state.connected,
        reason: state.connected ? null : 'SSE_NOT_CONNECTED',
        stop: async () => {
            try { controller.abort(); } catch { /* 已关 */ }
            try { await Promise.race([pump, sleep(1_000)]); } catch { /* 忽略 */ }
            return state.frames;
        },
        snapshot: () => ({ frames: state.frames, names: [...state.names] }),
    };
}

/**
 * 把一次 drive 的读数做成 receipt。**纯函数**（不碰网络/时钟），便于用例直接断言。
 */
export function buildDriveReceipt(input) {
    // 复用共享词表：不许自造第五个 verdict 词（与「不许往 GATES 加第 7 条」同一条纪律）。
    if (!VERDICTS.includes(input.verdict)) {
        throw new Error(`drive receipt 的 verdict 必须是 ${VERDICTS.join('/')} 之一，实为 "${input.verdict}"`);
    }
    const receipt = createReceipt({
        gate: DRIVE_GATE,
        verdict: input.verdict,
        code: input.code,
        numbers: input.numbers ?? {},
        command: input.command,
        durationMs: input.durationMs,
        executed: input.executed ?? {},
        reason: input.reason ?? null,
        at: input.at,
    });
    return { ...receipt, drive: input.drive };
}

/**
 * **假绿判据**（`isFakeGreen` 的语义，drive 的工作计数是事件数）。
 *
 * <p>「0 事件」与「跑了一串事件」在退出码上无法区分 ⇒ 只有这里能区分。</p>
 */
export function isDriveFakeGreen(receipt) {
    if (receipt?.verdict !== 'pass') return false;
    const events = receipt.executed?.events;
    return typeof events !== 'number' || !(events > 0);
}

/**
 * drive receipt 的结构校验：共享校验器 + **白名单减去「未知门」一类** + drive 专有断言。
 *
 * @returns {{ok: boolean, problems: string[]}}
 */
export function validateDriveReceipt(receipt, options = {}) {
    const shared = validateReceipt(receipt, options);
    const problems = shared.problems.filter(
        (problem) => !(receipt?.gate === DRIVE_GATE && UNKNOWN_GATE_PROBLEM.test(problem)),
    );
    if (receipt?.gate !== DRIVE_GATE) {
        problems.push(`gate 必须是 "${DRIVE_GATE}"，实为 "${String(receipt?.gate)}"`);
    }
    if (!receipt?.drive || typeof receipt.drive !== 'object') {
        problems.push('drive 缺失：receipt 必须说清「哪个会话、哪个 run、多少个事件」');
    } else {
        // 建会话**之前**的失败（绑定解析 / principal 发现 / CP 拒绝 create）没有 sessionId，
        // 但必须保留可读原因 —— 空串 + created:false + runId:null 是「会话从未存在」的合法形状；
        // 除此之外（已建会话 / 已有 run / 非字符串）仍拒收，不放宽假绿缝。
        const neverCreated = receipt.drive.sessionId === '' && receipt.drive.created === false && receipt.drive.runId === null;
        if (!neverCreated && (typeof receipt.drive.sessionId !== 'string' || receipt.drive.sessionId.trim() === '')) {
            problems.push('drive.sessionId 为空');
        }
        if (receipt.drive.runId !== null && typeof receipt.drive.runId !== 'string') {
            problems.push('drive.runId 必须是字符串或 null');
        }
    }
    return { ok: problems.length === 0, problems };
}

/**
 * 轮询 run 到终态。
 *
 * @returns {Promise<{outcome: string, status: string|null, terminalOutcome: string|null,
 *                    errorCode: string|null, waitedMs: number, polls: number}>}
 *          outcome ∈ TERMINAL | AWAITING_APPROVAL | TIMEOUT | HTTP_ERROR
 */
export async function pollRunToTerminal({ client, runId, waitMs, sleep, pollIntervalMs = POLL_INTERVAL_MS, now = Date.now }: any): Promise<any> {
    const started = now();
    let polls = 0;
    for (;;) {
        polls += 1;
        const response = await client.call('GET', `/api/v1/chat/runs/${encodeURIComponent(runId)}`);
        const body = response.body ?? {};
        const status = typeof body.status === 'string' ? body.status : null;
        const snapshot = {
            status,
            terminalOutcome: typeof body.terminalOutcome === 'string' ? body.terminalOutcome : null,
            errorCode: typeof body.errorCode === 'string' ? body.errorCode : null,
            waitedMs: now() - started,
            polls,
        };
        if (status !== null && TERMINAL_STATUSES.has(status)) return { outcome: 'TERMINAL', ...snapshot };
        if (status === 'awaiting_approval') return { outcome: 'AWAITING_APPROVAL', ...snapshot };
        if (response.status === 0 || response.status >= 500 || response.status === 404) {
            return { outcome: 'HTTP_ERROR', ...snapshot, httpStatus: response.status, code: response.code };
        }
        if (now() - started >= waitMs) return { outcome: 'TIMEOUT', ...snapshot };
        await sleep(pollIntervalMs);
    }
}

/** receipt 里要留一条**可复现**的命令（契约要求 command 非空）。正文不落 receipt（可能很长）。 */
export function commandLine({ workspaceId, content, timeoutSeconds, sessionId, keepSession, principalId = null }: any) {
    return [
        'node packages/xihe-cli/bin.mjs drive',
        `--workspace ${workspaceId}`,
        `--content <${content.length} chars>`,
        `--timeout ${timeoutSeconds}`,
        sessionId ? `--session ${sessionId}` : '',
        // 显式 principal 才进可复现命令行；发现来源记在 drive.principalSource，不冒充显式参数。
        principalId ? `--principal ${principalId}` : '',
        keepSession ? '--keep-session' : '',
    ].filter(Boolean).join(' ');
}

/**
 * 结算 receipt：结构不合格时**不许**当成结论（宁可判 error，e.g. 有人改了 drive 形状）。
 */
export function finalizeDriveReceipt({ verdict, code, reason, drive, command, durationMs, now = Date.now }: any) {
    const receipt = buildDriveReceipt({
        verdict,
        code,
        numbers: { events: drive.events, waitedMs: drive.waitedMs, polls: drive.polls },
        executed: { events: drive.events },
        command,
        durationMs,
        reason,
        at: new Date(now()).toISOString(),
        // drive.reason 是**机读**的失败原因码（NO_EVENTS / RUN_TIMEOUT / SSE_* …），优先保留它；
        // 只有它为空（非预期异常那条路）时才回落到人读文案。人读文案始终在 receipt.reason。
        drive: { ...drive, reason: drive.reason ?? reason },
    });
    const checked = validateDriveReceipt(receipt);
    if (!checked.ok) {
        return {
            receipt: {
                ...receipt,
                verdict: 'error',
                code: CODES.E_SCHEMA,
                reason: `receipt 结构不合格：${checked.problems.join('; ')}`,
            },
            exitCode: 1,
        };
    }
    return { receipt, exitCode: verdict === 'pass' ? 0 : 1 };
}

/**
 * 驱动一次 chat 到终态。所有外部依赖可注入（用例不需要栈）。
 *
 * <p><b>结构要点</b>：先把判定收成 `[verdict, code, reason]`，收尾（关流 → 删会话）之后再产 receipt。
 * 第一版把收尾写在 `finally` 里、receipt 在 `try` 内提前构造，结果 `drive.events` 恒是 0（假绿判据
 * 与「事件数」都会错），故此处顺序不能倒。</p>
 *
 * @returns {Promise<{receipt: object, exitCode: number}>}
 */
export async function driveChat({
    apiBase, fetchImpl, token, workspaceId, content, timeoutSeconds = DEFAULT_TIMEOUT_SECONDS,
    sessionId = null, branchId = null, keepSession = false, principalId = null,
    now = Date.now, sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms)),
}: any) {
    const started = now();
    const client = createClient({ apiBase, fetchImpl, token, workspaceId });
    const drive = {
        sessionId: sessionId ?? '',
        branchId: branchId ?? null,
        // receipt 必须说清 principal 是谁、从哪来（explicit / discovered:*）；复用会话时为 null。
        agentPrincipalId: null,
        principalSource: null,
        runId: null,
        created: false,
        sessionDeleted: false,
        events: 0,
        eventNames: [],
        terminalStatus: null,
        terminalOutcome: null,
        errorCode: null,
        waitedMs: 0,
        polls: 0,
        reason: null,
    };
    let createdSession = false;
    let stream = null;

    const steps = async () => {
        if (sessionId === null) {
            const resolved: any = await resolveSessionBinding({ client, stack: 'drive' });
            if (resolved.error) {
                drive.reason = resolved.error.code;
                return ['error', CODES.E_UNPARSABLE, `无法解析会话绑定：${resolved.error.message}`];
            }
            // agentPrincipalId 必填。显式 --principal 优先；否则只读发现。
            // 落点 = drive 侧对 bindingRequestBody 返回值 spread 补字段（不动 session-binding.mjs）。
            if (principalId !== null) {
                drive.agentPrincipalId = principalId;
                drive.principalSource = 'explicit';
            } else {
                const found = await discoverDrivePrincipal({ client, workspaceId });
                if (found.error) {
                    drive.reason = found.error.code;
                    return ['error', CODES.E_UNPARSABLE, `无法确定 agentPrincipalId：${found.error.message}`];
                }
                drive.agentPrincipalId = found.principalId;
                drive.principalSource = found.source;
            }
            const created = await client.call('POST', '/api/v1/sessions', {
                body: {
                    ...bindingRequestBody(resolved.binding, { title: `xihe-drive-${new Date(now()).toISOString()}` }),
                    agentPrincipalId: drive.agentPrincipalId,
                },
            });
            const newId = typeof created.body?.id === 'string' ? created.body.id
                : typeof created.body?.sessionId === 'string' ? created.body.sessionId : null;
            if (![200, 201].includes(created.status) || newId === null) {
                drive.reason = 'SESSION_CREATE_FAILED';
                // 绑定校验失败要可读：CP problem 的 code+detail 原样带出，再补处置指引（403/409/404）。
                const hint = principalRejectionHint(created.code);
                return ['error', CODES.E_UNPARSABLE,
                    `建会话失败（HTTP ${created.status}${created.code ? ` ${created.code}` : ''}）`
                    + `${created.detail ? `：${created.detail}` : ''}`
                    + `${hint ? `。${hint}` : ''}`
                    + `（principal=${drive.agentPrincipalId} source=${drive.principalSource}）`];
            }
            drive.sessionId = newId;
            drive.created = true;
            createdSession = true;
        }

        if (drive.branchId === null) {
            const branches = await client.call('GET', `/api/v1/sessions/${encodeURIComponent(drive.sessionId)}/branches`);
            const first = Array.isArray(branches.body?.items) ? branches.body.items[0]?.branchId : null;
            if (branches.status !== 200 || typeof first !== 'string') {
                drive.reason = 'SESSION_BRANCH_MISSING';
                return ['error', CODES.E_UNPARSABLE, '会话没有 root branch，无法发消息'];
            }
            drive.branchId = first;
        }

        // CP 要求先有活跃 SSE 订阅才接受 POST /chat（ChatController.java:813）。
        stream = await openEventStream({ apiBase, fetchImpl, token, workspaceId, sessionId: drive.sessionId, sleep, now });
        if (!stream.connected) {
            drive.reason = stream.reason ?? 'SSE_NOT_CONNECTED';
            return ['error', CODES.E_UNPARSABLE,
                `事件流未连上（${drive.reason}）：没有订阅时 CP 一定 409 SSE_SUBSCRIPTION_REQUIRED，发消息无从谈起`];
        }

        const sent = await client.call('POST', '/api/v1/chat', {
            body: { sessionId: drive.sessionId, branchId: drive.branchId, content },
        });
        const runId = typeof sent.body?.runId === 'string' ? sent.body.runId : null;
        if (![200, 202].includes(sent.status) || runId === null) {
            drive.reason = sent.code ?? `CHAT_HTTP_${sent.status}`;
            return ['error', CODES.E_UNPARSABLE,
                `CP 没有受理这条消息（HTTP ${sent.status}${sent.code ? ` ${sent.code}` : ''}）⇒ 没有 run 可等`];
        }
        drive.runId = runId;

        const outcome = await pollRunToTerminal({ client, runId, waitMs: timeoutSeconds * 1000, sleep, now });
        drive.terminalStatus = outcome.status;
        drive.terminalOutcome = outcome.terminalOutcome ?? null;
        drive.errorCode = outcome.errorCode ?? null;
        drive.waitedMs = outcome.waitedMs;
        drive.polls = outcome.polls;

        // 终态与最后一帧事件之间有竞态：**有界等待**（有事件立刻走，无事件最多 SETTLE_MS）。
        const settleDeadline = now() + SETTLE_MS;
        while (stream.snapshot().frames === 0 && now() < settleDeadline) {
            await sleep(50);
        }

        if (outcome.outcome === 'TIMEOUT') {
            drive.reason = 'RUN_TIMEOUT';
            return ['error', CODES.E_UNPARSABLE,
                `等了 ${timeoutSeconds}s 仍未到终态（最后状态 ${outcome.status ?? 'unknown'}）⇒ 无法判定，不许当绿`];
        }
        if (outcome.outcome === 'AWAITING_APPROVAL') {
            drive.reason = 'AWAITING_APPROVAL';
            return ['error', CODES.E_UNPARSABLE,
                'run 停在 awaiting_approval：审批是人的动作，非交互驱动到此为止（请在 UI 处理或改策略）'];
        }
        if (outcome.outcome === 'HTTP_ERROR') {
            drive.reason = `RUN_POLL_HTTP_${outcome.httpStatus ?? 0}`;
            return ['error', CODES.E_UNPARSABLE,
                `轮询 run 失败（HTTP ${outcome.httpStatus ?? 0}${outcome.code ? ` ${outcome.code}` : ''}）⇒ 无法判定`];
        }
        if (outcome.status !== TERMINAL_SUCCESS) {
            drive.reason = `TERMINAL_${String(outcome.status).toUpperCase()}`;
            return ['fail', CODES.E_GATE_FAILED,
                `run 终态是 ${outcome.status}${outcome.errorCode ? `（${outcome.errorCode}）` : ''}`];
        }
        if (stream.snapshot().frames === 0) {
            drive.reason = 'NO_EVENTS';
            return ['error', CODES.E_FAKE_GREEN,
                'run 报成功但事件流一帧都没有 ⇒ 假绿（0 事件与「跑完了」在退出码上无法区分）'];
        }
        return ['pass', CODES.OK, null];
    };

    let verdict = 'error';
    let code: any = CODES.E_UNPARSABLE;
    let reason = null;
    try {
        [verdict, code, reason] = await steps();
    } catch (error) {
        // 非预期异常也不许静默：落成 error receipt，并把原因写进去（不吞栈信息，也不外泄 token）。
        reason = `驱动过程抛错：${String(error?.message ?? error)}`;
    } finally {
        if (stream) {
            drive.events = await stream.stop();
            drive.eventNames = stream.snapshot().names;
            stream = null;
        }
        if (createdSession && !keepSession) {
            const deleted = await client.call('DELETE', `/api/v1/sessions/${encodeURIComponent(drive.sessionId)}`);
            drive.sessionDeleted = deleted.status === 200 || deleted.status === 204;
        }
    }

    return finalizeDriveReceipt({
        verdict,
        code,
        reason,
        drive,
        command: commandLine({ workspaceId, content, timeoutSeconds, sessionId, keepSession, principalId }),
        durationMs: now() - started,
        now,
    });
}

/** 落盘：`.tmp/xh/receipts/drive/<时间戳>-<会话前缀>.json`；`--out` 可显式指定。 */
export function writeDriveReceipt({ receipt, root = projectRoot, out = null, now = Date.now }: any) {
    const target = out ?? path.join(
        driveReceiptDir(root),
        `drive-${new Date(now()).toISOString().replace(/[:.]/g, '-')}-${String(receipt.drive?.sessionId ?? 'nosession').slice(0, 8)}.json`,
    );
    fs.mkdirSync(path.dirname(target), { recursive: true });
    fs.writeFileSync(target, `${JSON.stringify(receipt, null, 2)}\n`, 'utf8');
    return target;
}

/** 供 help 与用例断言：本命令的用法行。 */
export const DRIVE_USAGE = 'drive --workspace <wsId> (--content <text> | --content-file <path>) [--principal <agentPrincipalId>] [--timeout <seconds>] [--session <id>] [--branch <id>] [--keep-session] [--out <file>] [--email <account>]';

/**
 * CLI 入口：`xihe drive --workspace <ws> --content <text> …`
 *
 * @returns {Promise<{exitCode: number, data: object}>}
 */
export async function runDriveCommand({ rest, env, fetchImpl, apiBase, promptSecret, root = projectRoot, dependencies = {} }: any) {
    const parsed = parseOptions(
        rest,
        ['--content', '--content-file', '--principal', '--session', '--branch', '--timeout', '--out', '--email', '--workspace'],
        ['--keep-session'],
    );
    if (parsed.positionals.length !== 0) {
        throw usageError('drive takes no positional arguments; use --content, --workspace and --timeout.');
    }
    let content = typeof parsed.values['--content'] === 'string' ? parsed.values['--content'] : '';
    const contentFile = typeof parsed.values['--content-file'] === 'string' ? parsed.values['--content-file'] : '';
    if (contentFile !== '') {
        if (content !== '') throw usageError('--content and --content-file are mutually exclusive.');
        try {
            content = fs.readFileSync(contentFile, 'utf8');
        } catch (error) {
            throw usageError(`--content-file is unreadable: ${String(error?.message ?? error)}`);
        }
    }
    if (content.trim() === '') {
        throw usageError('drive requires --content <text> (or --content-file <path>).');
    }
    // 工作区两个来源同一化（V12）：命令级 --workspace 与 XIHE_WORKSPACE_ID。全局层只在
    // `--workspace` 出现在**组名之前**时把它剥进 env 并在尾部回填，故这里两者都要看；
    // 两者不一致时 runCommand 已先按 V12 抛 INVALID_ARGUMENT，此处只做「取到值」。
    const fromFlag = typeof parsed.values['--workspace'] === 'string' ? parsed.values['--workspace'].trim() : '';
    const fromEnv = typeof env?.XIHE_WORKSPACE_ID === 'string' ? env.XIHE_WORKSPACE_ID.trim() : '';
    const workspaceId = fromFlag !== '' ? fromFlag : fromEnv;
    if (workspaceId === '') {
        throw usageError('drive requires a workspace: pass --workspace <wsId> or set XIHE_WORKSPACE_ID.');
    }
    const timeoutSeconds = positiveSeconds(parsed.values['--timeout'], DEFAULT_TIMEOUT_SECONDS);
    // --principal 可选；给了就必须是 UUID 形状（OpenAPI format:uuid），空串按未给处理。
    const principalRaw = typeof parsed.values['--principal'] === 'string' ? parsed.values['--principal'].trim() : '';
    if (principalRaw !== '' && !UUID_SHAPE.test(principalRaw)) {
        throw usageError('--principal must be an agent principal UUID (see xihe agent list).');
    }
    const principalId = principalRaw !== '' ? principalRaw : null;
    const token = await login({ apiBase, fetchImpl, env, options: parsed.values, promptSecret });
    const result = await driveChat({
        apiBase,
        fetchImpl,
        token,
        workspaceId,
        content,
        timeoutSeconds,
        principalId,
        sessionId: typeof parsed.values['--session'] === 'string' ? parsed.values['--session'].trim() || null : null,
        branchId: typeof parsed.values['--branch'] === 'string' ? parsed.values['--branch'].trim() || null : null,
        keepSession: parsed.values['--keep-session'] === true,
        now: dependencies.nowImpl ?? Date.now,
        sleep: dependencies.sleepImpl ?? ((ms) => new Promise((resolve) => setTimeout(resolve, ms))),
    });
    const outPath = writeDriveReceipt({
        receipt: result.receipt,
        root,
        out: typeof parsed.values['--out'] === 'string' && parsed.values['--out'].trim() !== ''
            ? path.resolve(parsed.values['--out'].trim())
            : null,
    });
    return { exitCode: result.exitCode, data: { ...result.receipt, receiptPath: outPath } };
}
