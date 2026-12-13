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

import { CODES } from '../../packages/xhkit/src/lib/gate-receipt.mts';
import { CliError, createDataClient, login, parseOptions } from './provider.mts';
import { bindingRequestBody, resolveSessionBinding } from './session-binding.mjs';
import { commandLine, driveReceiptDir, finalizeDriveReceipt } from './drive-receipt.mts';
import {
    openEventStream, pollRunToTerminal, SETTLE_MS, TERMINAL_SUCCESS,
} from './drive-stream.mts';

const projectRoot = fileURLToPath(new URL('../../', import.meta.url));

const DEFAULT_TIMEOUT_SECONDS = 180;
const MAX_TIMEOUT_SECONDS = 3600;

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
    const client = createDataClient({
        apiBase, fetchImpl, token, workspaceId,
        authorization: 'always', workspaceMode: 'if-set',
    });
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

// Receipt construction and transport live in drive-receipt.mts / drive-stream.mts;
// re-exported here so `./drive.mts` stays the single import surface for callers.
export {
    DRIVE_GATE, buildDriveReceipt, commandLine, driveReceiptDir, finalizeDriveReceipt,
    isDriveFakeGreen, validateDriveReceipt,
} from './drive-receipt.mts';
export { pollRunToTerminal } from './drive-stream.mts';
