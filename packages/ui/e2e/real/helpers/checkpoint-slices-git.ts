/**
 * checkpoint slice 夹具的 git/shadow 读数与等待原语（real Runtime 影子仓 + CP 投影）。
 *
 * <p>由 `checkpoint-slices.spec.ts` 拆分而来。
 */
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { appendFileSync, existsSync, mkdirSync } from "node:fs";
import path from "node:path";
import { expect, type APIRequestContext } from "@playwright/test";
import { CP_URL } from "./journey";

// timeout-exempt: long E2E step(s) run at LONG_TIMEOUT_MS (default 30 s)
/**
 * @host matrix — Run checkpoint **slice model** on the
 * isolated real stack (native CP/Agent/Runtime + Docker Sandbox + fake LLM).
 *
 * Semantics under test (2026-09-16 slice model, spec/slice-model.md):
 *   - one slice per terminal capture: `refs/xihe/slices/<epochMs>-<hash>` in
 *     `<hostRoot>/.xihe-shadow/<workspaceId>.git`;
 *   - a no-change capture writes NO slice ref (host-side for-each-ref proof);
 *   - restore is git-native against the slice (`restore` for M/D, `delete` for
 *     A) with `acknowledgeTypeChanges`, per-path outcomes + `suspects`; excluded
 *     paths (`.env`, `node_modules/`, …) are never planned and never touched;
 *   - nested repositories are flattened: their files become
 *     ordinary blobs in the slice (restorable per file) and any `.git` is
 *     skipped and never enters the shadow object store.
 *
 * Runner invocations (the fake-LLM mode selects the runnable scenarios; the
 * others self-skip — `--llm-mode=`/`XIHE_E2E_LLM_MODE` are equivalent, the spec
 * path is relative to `packages/ui`, e2e-host.mjs documents the flag form):
 *   node scripts/e2e-host.mjs --llm-mode=write_file   --retries=0 e2e/real/checkpoint-slices.spec.ts
 *   node scripts/e2e-host.mjs --llm-mode=exec_command --retries=0 e2e/real/checkpoint-slices.spec.ts
 *   node scripts/e2e-host.mjs --llm-mode=read_file    --retries=0 e2e/real/checkpoint-slices.spec.ts
 *
 * Hard constraints (xh-host-e2e-pitfalls):
 *   - ONE registered user/workspace per process: retries would re-register and
 *     the Agent cannot rebind → serial mode + `retries: 0`;
 *   - a Run must be terminal before the next send (409 CHAT_IN_PROGRESS): every
 *     send first polls the ChatRun audit state to a terminal state;
 *   - no fixed sleeps: readiness uses expect.poll / explicit timeouts only;
 *   - the C0 baseline is materialized explicitly (first test) so slice-count
 *     deltas per Run are deterministic — otherwise the first Run under test
 *     would capture C0 and its own slice in one go.
 *
 * Evidence: structured observations are appended to
 * `.local/evidence/checkpoint-slices/<llm-mode>.jsonl` (consumed by the
 * the host matrix write-up).
 */

export const LLM_MODE = process.env.XIHE_E2E_LLM_MODE ?? "mock",
    RUN_ID = process.env.XIHE_E2E_RUN_ID ?? "";
export const PROJECT_DIR = path.resolve(process.cwd(), "../..");
// e2e-host passes XIHE_WORKSPACE_HOST_ROOT to its native services only; the
// Playwright env carries XIHE_E2E_RUN_ID and the runner root is
// <project>/.tmp/e2e-host/<run-id> (e2e-host.mjs:54).
export const HOST_ROOT =
    process.env.XIHE_WORKSPACE_HOST_ROOT ?? path.join(PROJECT_DIR, ".tmp", "e2e-host", RUN_ID);
export const EVIDENCE_DIR = path.join(PROJECT_DIR, ".local", "evidence", "checkpoint-slices");
// workspace this file's Agent binding was ensured for.
// the bound-principal chat session this spec sends through.

export const NONCE = Date.now().toString(36),
    SEED_FILE = `s0-seed-${NONCE}.md`;
export const SEED_CONTENT = `S0-SEED-${NONCE}-read-only-target\n`;

export const TERMINAL_RUN_PATTERN = /^(succeeded|failed|partial|ambiguous|cancelled)$/;
// A fresh user has no ChatRun before the first send.
export const SLICE_REF_PATTERN = /^refs\/xihe\/slices\/\d+-[0-9a-f]{40}$/;

export interface CheckpointChangedFile {
    status: string;
    path: string;
}

export interface WorkspaceCheckpointView {
    id: string;
    sliceRef: string | null;
    capturedAt: string | null;
    sourceRunId: string | null;
    sourceSessionId: string | null;
    predecessorRef: string | null;
    state: string;
    unrollableReason: string | null;
    changedCount: number;
    changedFiles: CheckpointChangedFile[];
    opaqueNestedRepos: string[];
    truncated: boolean;
    revert: {
        state: string;
        at: string | null;
        counts: Record<string, number> | null;
        ref: string | null;
        attemptCount?: number;
    } | null;
}

export interface PreviewEntry {
    path: string;
    action: string;
    state: string;
    reason?: string;
}

export interface PreviewBody {
    sliceRef: string;
    counts: { restore: number; delete: number; typeConflict: number };
    entries: PreviewEntry[];
    truncated: boolean;
}

export interface RevertEntry {
    path: string;
    outcome: string;
    reason?: string;
}

export interface RevertBody {
    sliceRef: string;
    counts: { restored: number; deleted: number; failed: number };
    entries: RevertEntry[];
    durationMs: number;
    suspects: string[];
}

export interface ProblemBody {
    code?: string;
    detail?: string;
}

// ── Evidence recorder ───────────────────────────────────────────────────────

export function record(scenario: string, observed: Record<string, unknown>): void {
    mkdirSync(EVIDENCE_DIR, { recursive: true });
    const line = JSON.stringify({
        at: new Date().toISOString(),
        mode: LLM_MODE,
        scenario,
        observed,
    });
    appendFileSync(path.join(EVIDENCE_DIR, `${LLM_MODE}.jsonl`), `${line}\n`);
}

export function sha256(input: string | Buffer): string {
    return createHash("sha256").update(input).digest("hex");
}

// ── Host shadow-git helpers ─────────────────────────────────────────────────

export function shadowGitDir(workspaceId: string): string {
    return path.join(HOST_ROOT, ".xihe-shadow", `${workspaceId}.git`);
}

/** Strict git call inside the workspace shadow repo (asserts exit 0). */
export function gitShadow(workspaceId: string, args: string[]): string {
    const result = spawnSync(
        "git",
        ["--git-dir", shadowGitDir(workspaceId), "-c", "core.quotepath=false", ...args],
        {
            encoding: "utf8",
        },
    );
    expect(result.status, `git ${args.join(" ")} failed: ${result.stderr}`).toBe(0);
    return (result.stdout ?? "").trim();
}

/** Slice refs of the workspace shadow repo; [] while the repo does not exist. */
export function listSliceRefs(workspaceId: string): string[] {
    if (!existsSync(shadowGitDir(workspaceId))) return [];
    const result = spawnSync(
        "git",
        [
            "--git-dir",
            shadowGitDir(workspaceId),
            "for-each-ref",
            "--format=%(refname)",
            "refs/xihe/slices",
        ],
        {
            encoding: "utf8",
        },
    );
    if (result.status !== 0) return [];
    return (result.stdout ?? "")
        .split(/\r?\n/)
        .map((line) => line.trim())
        .filter(Boolean);
}

export function listAllRefs(workspaceId: string): string[] {
    if (!existsSync(shadowGitDir(workspaceId))) return [];
    const result = spawnSync(
        "git",
        ["--git-dir", shadowGitDir(workspaceId), "for-each-ref", "--format=%(refname)"],
        {
            encoding: "utf8",
        },
    );
    if (result.status !== 0) return [];
    return (result.stdout ?? "")
        .split(/\r?\n/)
        .map((line) => line.trim())
        .filter(Boolean);
}

/** Plain git call in an arbitrary directory (nested-repo fixture). */
export function gitIn(cwd: string, args: string[]): string {
    const result = spawnSync(
        "git",
        ["-c", "core.autocrlf=false", "-c", "commit.gpgsign=false", ...args],
        {
            cwd,
            encoding: "utf8",
        },
    );
    expect(result.status, `git ${args.join(" ")} failed in ${cwd}: ${result.stderr}`).toBe(0);
    return (result.stdout ?? "").trim();
}

// ── CP API helpers ──────────────────────────────────────────────────────────

export async function runStatus(
    request: APIRequestContext,
    headers: Record<string, string>,
    runId: string,
): Promise<string> {
    const res = await request.get(`${CP_URL}/api/v1/chat/runs/${runId}`, { headers });
    if (!res.ok()) return `http-${res.status()}`;
    return ((await res.json()) as { status?: string }).status ?? "unknown";
}

/** Same-session sends must wait for the previous ChatRun to settle. */
