/**
 * task-12 C 组的栈/数据库/令牌读取与环境开关。
 *
 * <p>由 `team-c-group.spec.ts` 拆分而来。
 */
import { execFileSync } from "node:child_process";
import { mkdirSync, unlinkSync, writeFileSync } from "node:fs";
import path from "node:path";
import { type APIRequestContext } from "@playwright/test";
import { CP_URL } from "./journey";
import { LONG_TIMEOUT_MS } from "../../timeouts";
// timeout-exempt: C group is a real kill/restart lane (budgets come from env-driven constants, not literals).
/**
 * 真栈判据 C 组：B5 + C1–C4。
 *
 * 判据原文（不改写）：`spec/session/team-tasks.md` §5.1 B5 与 C1–C4。
 *
 * 车道（唯一合法形态）：**一次性 owned e2e-host 栈**
 *   `XIHE_E2E_TEAM_C=1 node scripts/e2e-host.mjs --jar-mode=use --llm-mode=spawn_agent \
 *      --retries=0 e2e/real/team-c-group.spec.ts`
 * 该形态下 runner 自己启动 CP/Agent/Runtime 并在本 spec 运行期间处于 `tests` 阶段，
 * 因此声明式停服窗口（`XIHE_E2E_EXPECTED_EXIT_DIR`，见 scripts/e2e-host.mjs:1340/
 * 1758/2270/2299 与 journey-b.spec.ts:127 的同构实现）会生效：本 spec 在 kill CP **之前**
 * 先写 `control-plane.json` 声明，runner 把这次非零退出判成 `declared`（记 spec+窗口），
 * 不再 abort 整栈。声明单次消费；kill 未发生时由 disposer 删掉。
 *
 * 明确禁止：共享 stack-2 上杀 CP；第二个栈编排。CP 的**重启**不在声明机制职责内，
 * 由本 spec 用 runner 启动它时的同一份命令/环境语义拉起并等 `/actuator/health`（同
 * journey-b 重启 Runtime 的做法）；teardown 时 runner 按 e2e 端口段回收该 detached 进程
 * （scripts/e2e-host.mjs:2438 注明的行为）。
 *
 * 读数落盘：每步写 `runs/<id>-<ts>.json`（默认 evidence 的 runs/ 由
 * `XIHE_TEAM_C_RUNS_DIR` 指定），退出码语义：
 *   0 全 PASS / 1 有 FAIL / 2 前置不满足 / 3 有 UNMEASURED（由驱动脚本读 summary 判定，
 *   本 spec 自身只保证「未跑项 = UNMEASURED/PRECONDITION_UNMET + 原因」，不留白当绿）。
 *
 * 分区：本文件是独占的新增文件；不改任何既有 spec、不新增共享 helper。
 */

/* ─────────────────────────────────────────────────────────────────────────────
 * 运行前提与读数落盘
 * ──────────────────────────────────────────────────────────────────────────── */

export const ENABLED = process.env.XIHE_E2E_TEAM_C === "1";
export const RUN_ID = process.env.XIHE_E2E_RUN_ID ?? "";
export const PROFILE = process.env.XIHE_E2E_PROFILE ?? "all";
export const CP_PORT = Number(process.env.XIHE_CP_PORT || "12631");
export const PG_CONTAINER = process.env.XIHE_E2E_PG_CONTAINER ?? "";
export const PG_DATABASE = process.env.XIHE_E2E_PG_DATABASE ?? "";
export const PG_USER = process.env.XIHE_E2E_PG_USER ?? "xihe";
/**
 * CP `/internal/v1/chat/runs/**` 是 run-lease 面：`RunLeaseEndpointPolicy.java:29-30` 把它
 * 归给 `RunLeaseOperations.CHAT_RUN`，而 `CAP_INTERNAL_SERVICE` 只由
 * `AgentRunTokenAuthentication.java:16` 授予。因此在 harness 能签发 per-run lease 之前，
 * 本组门保持关闭（已退役的共享 token 与任何方向性服务 token 都无法替代 lease）。
 */
export const RUN_LEASE_CREDENTIAL_AVAILABLE = false;
/**
 * 环境缺失是唯一保留 `test.skip` 的一类（并在文件头一次性声明）：
 * C4 需要 write_file fake-LLM lane、B5 需要 spawn_agent lane。
 * 产品行为不满足（admission 非 202、缺 pending 行等）一律硬失败，不得 skip。
 */
export const LLM_MODE = process.env.XIHE_E2E_LLM_MODE ?? "";
export const WRITE_FILE_LANE = LLM_MODE === "write_file";
export const SPAWN_AGENT_LANE = LLM_MODE === "spawn_agent";
export const HOST_ROOT =
    process.env.XIHE_WORKSPACE_HOST_ROOT ??
    path.resolve(process.cwd(), "../../.tmp/e2e-host", RUN_ID || "unknown-run");
export const RUNS_DIR = process.env.XIHE_TEAM_C_RUNS_DIR
    ? path.resolve(process.env.XIHE_TEAM_C_RUNS_DIR)
    : path.resolve(process.cwd(), "../../.tmp/task12c/runs");

/** 等待预算：全部来自常量/环境，不写字面量（scripts/check-e2e-timeouts.mjs）。 */
export const BUDGET = {
    test: Number(process.env.XIHE_TEAM_C_TEST_MS ?? 540000),
    boot: Number(process.env.XIHE_TEAM_C_BOOT_MS ?? 240000),
    wait: Number(process.env.XIHE_TEAM_C_WAIT_MS ?? 120000),
    short: Number(process.env.XIHE_TEAM_C_SHORT_MS ?? 30000),
};

export type Status = "PASS" | "FAIL" | "PRECONDITION_UNMET" | "UNMEASURED";

export interface Check {
    criterion: string;
    check: string;
    expected: string;
    observed: string;
    status: Status;
    at: string;
}

export const SECRETS: string[] = [];

export function scrub(text: unknown): string {
    let out = String(text ?? "");
    for (const secret of SECRETS) {
        if (secret && secret.length >= 8) out = out.split(secret).join("[REDACTED]");
    }
    return out;
}

export function stamp(): string {
    return new Date()
        .toISOString()
        .replace(/[-:.TZ]/g, "")
        .slice(0, 14);
}

export function writeRunFile(id: string, payload: Record<string, unknown>): string {
    mkdirSync(RUNS_DIR, { recursive: true });
    const file = path.join(RUNS_DIR, `${id}-${stamp()}.json`);
    writeFileSync(
        file,
        `${JSON.stringify({ id, runId: RUN_ID, writtenAt: new Date().toISOString(), ...payload }, null, 2)}\n`,
        "utf8",
    );
    return file;
}

/* ─────────────────────────────────────────────────────────────────────────────
 * 等待原语（禁止固定 sleep）
 * ──────────────────────────────────────────────────────────────────────────── */

export async function pollUntil<T>(
    probe: () => Promise<T> | T,
    predicate: (value: T) => boolean,
    timeoutMs: number,
    intervalMs = 1500,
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

/* ─────────────────────────────────────────────────────────────────────────────
 * 真栈读面：psql（隔离容器内本地 socket，无需密码）与内部等待口
 * ──────────────────────────────────────────────────────────────────────────── */

export function psql(sql: string): string[][] {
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
        { encoding: "utf8" },
    ).trim();
    if (!out) return [];
    return out
        .split(/\r?\n/)
        .map((line) => line.split("|~|"))
        .filter((row) => row.length > 1 || (row[0] ?? "") !== "");
}

export function psqlScalar(sql: string): string {
    return psql(sql)[0]?.[0] ?? "";
}

export type Mouth = "user-questions" | "approval";

export interface MouthItem {
    questionId?: string;
    requestId?: string;
    state?: string;
    answer?: string;
    expiresAt?: string;
}

export interface MouthEnvelope {
    runId?: string;
    items?: MouthItem[];
}

export async function readWaitingMouth(
    request: APIRequestContext,
    mouth: Mouth,
    runId: string,
): Promise<{ status: number; body: MouthEnvelope; text: string }> {
    const response = await request.get(
        `${CP_URL}/internal/v1/chat/runs/${encodeURIComponent(runId)}/${mouth}/waiting`,
        {
            // No credential exists for this lease-only surface (see
            // RUN_LEASE_CREDENTIAL_AVAILABLE); the caller is gated on it.
            headers: { Accept: "application/json" },
            timeout: LONG_TIMEOUT_MS,
        },
    );
    const text = await response.text();
    let body: MouthEnvelope = {};
    try {
        body = JSON.parse(text) as MouthEnvelope;
    } catch {
        body = {};
    }
    return { status: response.status(), body, text };
}

/* ─────────────────────────────────────────────────────────────────────────────
 * 声明式停服窗口（与 journey-b.spec.ts:127 同构；不新增共享 helper）
 * ──────────────────────────────────────────────────────────────────────────── */

export interface Declaration {
    file: string;
    dispose: () => void;
}

export function declareExpectedServiceExit(service: string, windowMs = 120000): Declaration {
    const dir = process.env.XIHE_E2E_EXPECTED_EXIT_DIR;
    if (!dir) return { file: "", dispose: () => {} };
    const file = path.join(dir, `${service}.json`);
    const startedAt = Date.now();
    try {
        mkdirSync(dir, { recursive: true });
        writeFileSync(
            file,
            JSON.stringify({
                service,
                spec: "team-c-group.spec.ts:kill-control-plane",
                startedAt,
                expiresAt: startedAt + windowMs,
            }),
            "utf8",
        );
    } catch {
        return { file, dispose: () => {} };
    }
    return {
        file,
        dispose: () => {
            try {
                unlinkSync(file);
            } catch {
                // already consumed by the runner
            }
        },
    };
}

/* ─────────────────────────────────────────────────────────────────────────────
 * CP 进程控制：只在 e2e 端口段上，且只在 owned 一次性栈
 * ──────────────────────────────────────────────────────────────────────────── */

// scripts/lib/kill-guard.mjs:26-27 —— 同一端口段；runner teardown 只回收这一段里的残留监听。
export const E2E_PORT_MIN = Number(process.env.XIHE_E2E_PORT_MIN ?? 27000);
export const E2E_PORT_MAX = Number(process.env.XIHE_E2E_PORT_MAX ?? 29999);
