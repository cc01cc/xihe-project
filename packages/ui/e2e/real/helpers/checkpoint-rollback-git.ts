/**
 * checkpoint rollback 夹具的 git/shadow 读数、run 终态轮询与 CP 投影读取。
 *
 * <p>由 `checkpoint-rollback.spec.ts` 拆分而来。
 */
import { spawnSync } from "node:child_process";
import path from "node:path";
import {
    ensureAgentWorkspaceBinding,
    ensureChatBinding,
    waitForControlPlaneAgentReady,
} from "./journey";
import { expect, type APIRequestContext, type Locator, type Page } from "@playwright/test";
import { LONG_TIMEOUT_MS } from "../../timeouts";
import { rollbackState } from "./checkpoint-rollback-state";
// timeout-exempt: long E2E step(s) run at LONG_TIMEOUT_MS (default 30 s)

/**
 * Workspace checkpoint slice restore, real host stack.
 *
 * Scenarios (all assertions are request/response/persistence/visible-result):
 *   S1  L1 write_file  : approve → file on host → capture → workspace list → UI preview (no raw
 *                        contents in the payload) → UI revert → localized checkpoint marker + ledger item.
 *   S2  L2 exec/shell  : command writes through the shell; captured change set includes the file.
 *   S3  post-slice edit: the file is edited through the UI file panel after the run; preview
 *                        lists the restore action and the target slice replaces the edit.
 *   S4  non-git        : asserts `HOST_ROOT/<ws>/.git` is absent, reruns the S1 flow.
 *   S5  no slice       : a read-only run gets no workspace slice row; restore answers 409.
 *   S6  concurrency    : revert while the run is active is rejected; back-to-back executes are
 *                        idempotent (second all-noop) and RunCheckpoint persists revert attempts.
 *   S7  dual diff      : this-run (shadow) and pending-commit (git status) render separately.
 *
 * Documented runner invocations (scripts/e2e-host.mjs starts the isolated stack; the fake-LLM
 * mode selects which scenarios run — the others self-skip). The flag form is the runner's own
 * documented usage (e2e-host.mjs:859); `XIHE_E2E_LLM_MODE=<mode>` works the same and takes
 * precedence, so use one form at a time:
 *   node scripts/e2e-host.mjs --llm-mode=write_file   --retries=0 e2e/real/checkpoint-rollback.spec.ts
 *   node scripts/e2e-host.mjs --llm-mode=exec_command --retries=0 e2e/real/checkpoint-rollback.spec.ts
 *   node scripts/e2e-host.mjs --llm-mode=read_file    --retries=0 e2e/real/checkpoint-rollback.spec.ts
 *
 * Constraints baked into the helpers:
 *  - One registered user/workspace per process — the Agent keeps ONE MCP workspace binding and
 *    retries would re-register (host specs run with --retries=0).
 *  - A terminal run is required before the next send (CHAT_IN_PROGRESS 409 otherwise); every
 *    send waits on the ChatRun domain state.
 *  - No screenshot baselines (spec/testing §7): assertions are DOM/request/server-value based.
 */

export const CP_URL = `http://localhost:${process.env.XIHE_CP_PORT || "12631"}`;
// e2e-host passes XIHE_WORKSPACE_HOST_ROOT to its native services only; the Playwright env
// carries XIHE_E2E_RUN_ID and the runner root is <project>/.tmp/e2e-host/<run-id> (e2e-host.mjs:54).
export const HOST_ROOT =
    process.env.XIHE_WORKSPACE_HOST_ROOT ??
    (process.env.XIHE_E2E_RUN_ID
        ? path.resolve(process.cwd(), "../../.tmp/e2e-host", process.env.XIHE_E2E_RUN_ID)
        : path.resolve(process.cwd(), "../../.xihe-workspaces"));
export const LLM_MODE = process.env.XIHE_E2E_LLM_MODE ?? "mock";
export const EVIDENCE_DIR = path.resolve(
    process.cwd(),
    "../../.local/evidence/checkpoint-rollback",
);
// workspace this file's Agent binding was ensured for.
// bound-principal chat session this spec sends through.
export const BASELINE_FILE = ".xihe-checkpoint-rollback-baseline.txt",
    BASELINE_CONTENT = "checkpoint rollback baseline\n";

export const TERMINAL_RUN_STATUSES = [
    "succeeded",
    "failed",
    "partial",
    "ambiguous",
    "cancelled",
] as const;
export const TERMINAL_RUN_PATTERN = new RegExp(`^(${TERMINAL_RUN_STATUSES.join("|")})$`);
export interface CheckpointChangedFile {
    status: string;
    path: string;
}

export interface CheckpointView {
    id: string;
    sliceRef: string | null;
    capturedAt: string | null;
    sourceRunId: string | null;
    sourceSessionId: string | null;
    predecessorRef: string | null;
    state: string;
    changedCount: number;
    changedFiles: CheckpointChangedFile[];
    opaqueNestedRepos: string[];
    truncated: boolean;
    unrollableReason: string | null;
    revert: {
        state: string;
        at: string | null;
        counts: Record<string, number> | null;
        ref: string | null;
        attemptCount: number;
    } | null;
}

export interface RevertPreviewBody {
    sliceRef: string;
    counts: { restore: number; delete: number; typeConflict: number };
    entries: Array<{ path: string; action: string; state: string; reason?: string }>;
    truncated: boolean;
}

export interface RevertResultBody {
    sliceRef: string;
    counts: { restored: number; deleted: number; failed: number };
    entries: Array<{ path: string; outcome: string; reason?: string }>;
    durationMs: number;
    suspects: string[];
}

export interface ProblemBody {
    code?: string;
    detail?: string;
    reason?: string;
    paths?: string[];
    [key: string]: unknown;
}

export interface WriteFlow {
    runId: string;
    hostFile: string;
    view: CheckpointView;
}

// ── Browser helpers ─────────────────────────────────────────────────────────

export function seedPage(page: Page, token: string, wsId: string): void {
    page.addInitScript((t) => localStorage.setItem("xihe-token", t), token);
    page.addInitScript(
        (raw) => localStorage.setItem("xihe-user", raw),
        JSON.stringify({ workspaceId: wsId }),
    );
    page.addInitScript((ws) => localStorage.setItem("xihe-workspace", JSON.stringify(ws)), {
        id: wsId,
        name: "Default Workspace",
    });
}

export function listSliceRefs(workspaceId: string): string[] {
    const gitDir = path.join(HOST_ROOT, ".xihe-shadow", `${workspaceId}.git`);
    const result = spawnSync(
        "git",
        ["--git-dir", gitDir, "for-each-ref", "--format=%(refname)", "refs/xihe/slices"],
        { encoding: "utf8" },
    );
    if (result.status !== 0) return [];
    return result.stdout
        .split(/\r?\n/)
        .map((line) => line.trim())
        .filter(Boolean);
}

/**
 * Send a chat message and wait for the real request plus visible user bubble.
 */
export async function sendChat(
    page: Page,
    request: APIRequestContext,
    headers: Record<string, string>,
    text: string,
): Promise<void> {
    // workspace-tool chats need the Agent bound to THIS spec's
    // workspace (single-binding product rule); no-op when already bound.
    if (rollbackState.agentBindingWorkspaceId)
        await ensureAgentWorkspaceBinding(rollbackState.agentBindingWorkspaceId);
    // The rebind restarts the Agent; CP's cached health gates chat admission, and a
    // queued `agent_down` Run can end without a `done` → CP marks it `ambiguous`.
    await waitForControlPlaneAgentReady(request, headers);
    // chat admission requires an explicit Session binding.
    if (rollbackState.rollbackSessionId)
        await ensureChatBinding(page, rollbackState.rollbackSessionId);
    const input = page.locator('[data-testid="chat-input"]'),
        send = page.locator('[data-testid="chat-send-button"]');
    await input.fill(text);
    await expect(send).toBeEnabled({ timeout: LONG_TIMEOUT_MS });
    const response = page.waitForResponse(
        (item) => item.url().endsWith("/api/v1/chat") && item.request().method() === "POST",
        { timeout: LONG_TIMEOUT_MS },
    );
    await send.click();
    const chatResponse = await response;
    expect(chatResponse.ok(), `chat request failed with ${chatResponse.status()}`).toBeTruthy();
    await expect(page.locator('[data-slot="message"][data-align="end"]').first()).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
}

export async function openWorkspace(page: Page, token: string, wsId: string): Promise<void> {
    seedPage(page, token, wsId);
    await page.goto(`/workbench/${wsId}/session/${rollbackState.rollbackSessionId}`, {
        waitUntil: "load",
    });
    await expect(page.locator('[data-testid="chat-input"]'), "workspace chat input").toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
}

/** Last checkpoint marker in the timeline (its message is the latest run). */
export function latestMarker(page: Page): Locator {
    return page.locator('[data-testid="run-checkpoint-marker"]').last();
}

// ── API helpers ─────────────────────────────────────────────────────────────

/** Wait until the latest ChatRun is terminal (the run send gate). */
export async function awaitPreviousRunSettled(
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
): Promise<void> {
    // A workspace with no prior ChatRun is trivially settled — a strict terminal
    // wait fails on the empty list (the first Run has nothing to wait for).
    await expect
        .poll(
            async () => {
                const res = await request.get(
                    `${CP_URL}/api/v1/audit/entries?type=chat_run&size=5&workspaceId=${encodeURIComponent(workspaceId)}`,
                    { headers },
                );
                if (!res.ok()) return "unavailable";
                const body = (await res.json()) as { entries?: Array<{ status?: string }> };
                const entries = body.entries ?? [];
                if (entries.length === 0) return "settled";
                return TERMINAL_RUN_PATTERN.test(entries[0]?.status ?? "") ? "settled" : "pending";
            },
            { timeout: LONG_TIMEOUT_MS, intervals: [2000] },
        )
        .toBe("settled");
}

/** The newest ChatRun audit entry — i.e. the run just started. */
export async function currentRunId(
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
): Promise<string> {
    let runId = "";
    await expect
        .poll(
            async () => {
                const res = await request.get(
                    `${CP_URL}/api/v1/audit/entries?type=chat_run&workspaceId=${workspaceId}&size=5`,
                    { headers },
                );
                if (!res.ok()) return "pending";
                const body = (await res.json()) as {
                    entries?: Array<{ id?: string; runId?: string }>;
                };
                const entry = body.entries?.find((candidate) => candidate.runId || candidate.id);
                const current = entry?.runId ?? entry?.id;
                if (!current) return "pending";
                runId = current;
                return "found";
            },
            { timeout: LONG_TIMEOUT_MS, intervals: [1000] },
        )
        .toBe("found");
    return runId;
}
