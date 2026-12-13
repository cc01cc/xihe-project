/**
 * Drive receipt domain: the `drive-chat` gate name, the receipts directory, receipt
 * construction, the fake-green predicate, structural validation, the reproducible
 * command line and the finalizer. Split out of drive.mts to stay under the 500-line
 * product budget; drive.mts re-exports the same symbol set.
 */
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { CODES, VERDICTS, createReceipt, validateReceipt } from '../../packages/xhkit/src/lib/gate-receipt.mts';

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

/** 共享校验器「未知门」那一类问题的文案形态。白名单只减这一种，且只在 gate === DRIVE_GATE 时减。 */
const UNKNOWN_GATE_PROBLEM = /^未知门 /;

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
