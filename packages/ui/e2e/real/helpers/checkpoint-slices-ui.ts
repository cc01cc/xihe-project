/**
 * checkpoint slice 夹具的 UI 开工作区 / 起 run / 审批与 host 文件等待步骤。
 *
 * <p>由 `checkpoint-slices.spec.ts` 拆分而来。
 */
import { readFileSync } from "node:fs";
import { expect, type APIRequestContext, type Page } from "@playwright/test";
import {
    CP_URL,
    ensureAgentWorkspaceBinding,
    ensureChatBinding,
    seedPage,
    waitForControlPlaneAgentReady,
    type JourneyContext,
} from "./journey";
import { EXPECT_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../../timeouts";
import {
    TERMINAL_RUN_PATTERN,
    type WorkspaceCheckpointView,
    type PreviewBody,
    type RevertBody,
    type ProblemBody,
    runStatus,
} from "./checkpoint-slices-git";
import { sliceState } from "./checkpoint-slices-state";

export async function awaitPreviousRunSettled(
    request: APIRequestContext,
    headers: Record<string, string>,
): Promise<void> {
    // A fresh workspace has no prior ChatRun — that is trivially settled. A strict
    // terminal-status wait would fail on the empty list, so treat "no runs yet" as
    // settled here (the first Run of the spec has nothing to wait for).
    await expect
        .poll(
            async () => {
                const res = await request.get(
                    `${CP_URL}/api/v1/audit/entries?type=chat_run&size=5`,
                    { headers },
                );
                if (!res.ok()) return "unavailable";
                const body = (await res.json()) as { entries?: Array<{ status?: string }> };
                const entries = body.entries ?? [];
                if (entries.length === 0) return "settled";
                return TERMINAL_RUN_PATTERN.test(entries[0]?.status ?? "") ? "settled" : "pending";
            },
            { timeout: LONG_TIMEOUT_MS, intervals: [1000, 2000] },
        )
        .toBe("settled");
}

export async function awaitRunTerminal(
    request: APIRequestContext,
    headers: Record<string, string>,
    runId: string,
): Promise<string> {
    await expect
        .poll(() => runStatus(request, headers, runId), {
            timeout: LONG_TIMEOUT_MS,
            intervals: [1000, 2000],
        })
        .toMatch(TERMINAL_RUN_PATTERN);
    return runStatus(request, headers, runId);
}

/** The terminal capture is asynchronous after the Run's terminal transition. */
export async function awaitCheckpointCaptured(
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
    runId: string,
    timeoutMs: number,
): Promise<WorkspaceCheckpointView> {
    let view: WorkspaceCheckpointView | undefined;
    await expect
        .poll(
            async () => {
                const res = await request.get(
                    `${CP_URL}/api/v1/workspaces/${workspaceId}/checkpoints`,
                    {
                        headers,
                    },
                );
                if (!res.ok()) return `http-${res.status()}`;
                const rows = (await res.json()) as WorkspaceCheckpointView[];
                view = rows.find((row) => row.sourceRunId === runId);
                return view?.state ?? "pending";
            },
            { timeout: timeoutMs, intervals: [1000, 2000] },
        )
        .toBe("captured");
    if (!view) throw new Error(`checkpoint projection never became readable for run ${runId}`);
    return view;
}

/** Wait (bounded) until a projection row exists for the run; null = no row. */
export async function awaitCheckpointSettledOrNone(
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
    runId: string,
    timeoutMs: number,
): Promise<WorkspaceCheckpointView | null> {
    let view: WorkspaceCheckpointView | null = null;
    try {
        await expect
            .poll(
                async () => {
                    const res = await request.get(
                        `${CP_URL}/api/v1/workspaces/${workspaceId}/checkpoints`,
                        { headers },
                    );
                    if (!res.ok()) return `http-${res.status()}`;
                    const rows = (await res.json()) as WorkspaceCheckpointView[];
                    view = rows.find((row) => row.sourceRunId === runId) ?? null;
                    return view ? view.state : "missing";
                },
                { timeout: timeoutMs, intervals: [1000, 2000] },
            )
            .not.toBe("missing");
    } catch {
        return null;
    }
    return view;
}

export async function previewRevert(
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
    sliceRef: string,
): Promise<{ status: number; body: PreviewBody & ProblemBody }> {
    const res = await request.post(
        `${CP_URL}/api/v1/workspaces/${workspaceId}/checkpoints/revert/preview`,
        { headers, data: { sliceRef } },
    );
    return { status: res.status(), body: (await res.json()) as PreviewBody & ProblemBody };
}

export async function executeRevert(
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
    sliceRef: string,
    acknowledgeTypeChanges: string[] = [],
): Promise<{ status: number; body: RevertBody & ProblemBody }> {
    const res = await request.post(
        `${CP_URL}/api/v1/workspaces/${workspaceId}/checkpoints/revert`,
        {
            headers,
            data: { sliceRef, acknowledgeTypeChanges },
        },
    );
    return { status: res.status(), body: (await res.json()) as RevertBody & ProblemBody };
}

export async function checkpointFile(
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
    sliceRef: string,
    filePath: string,
): Promise<string> {
    const res = await request.get(`${CP_URL}/api/v1/workspaces/${workspaceId}/checkpoints/blob`, {
        headers,
        params: { sliceRef, path: filePath },
    });
    expect(res.ok(), `checkpoint file ${res.status()} ${await res.text()}`).toBeTruthy();
    return res.text();
}

// ── Browser helpers (no fixed sleeps) ───────────────────────────────────────

export async function openWorkspace(page: Page, ctx: JourneyContext): Promise<void> {
    seedPage(page, ctx);
    // Checkpoint E2E bootstrap: sessions need a bound Agent principal,
    // so open the bootstrapped session's chat route directly rather than relying on
    // the removed auto-create path that left the workspace on its empty state.
    await page.goto(`/workbench/${ctx.workspaceId}/session/${sliceState.checkpointSessionId}`, {
        waitUntil: "load",
    });
    await expect(page.locator('[data-testid="chat-input"]'), "workspace chat input").toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
}

/**
 * Send a chat message and return the Run id from the `POST /api/v1/chat`
 * response. Retries cover the two known hazards without sleeps: a session
 * switch clearing the input asynchronously, and a click before the SSE
 * component hydrates that never POSTs .
 */
export async function startRun(
    page: Page,
    request: APIRequestContext,
    headers: Record<string, string>,
    text: string,
): Promise<string> {
    // keep the Agent's single MCP workspace bound to this spec.
    if (sliceState.agentBindingWorkspaceId)
        await ensureAgentWorkspaceBinding(sliceState.agentBindingWorkspaceId);
    // The Agent rebind restarts the process; CP's cached Agent health gates chat
    // admission. Without this wait the Run is queued with `agent_down` and can end
    // without a `done` event → CP synthesizes `ambiguous` (AGENT_DONE_MISSING).
    await waitForControlPlaneAgentReady(request, headers);
    // chat admission requires an explicit Session binding (READY chat
    // connection + template pin) — the send path binds the session first.
    if (sliceState.checkpointSessionId)
        await ensureChatBinding(page, sliceState.checkpointSessionId);
    const input = page.locator('[data-testid="chat-input"]'),
        send = page.locator('[data-testid="chat-send-button"]');
    await expect(input).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    for (let attempt = 0; attempt < 4; attempt += 1) {
        await input.click().catch(() => {});
        await input.fill(text).catch(() => {});
        try {
            await expect(send).toBeEnabled({ timeout: EXPECT_TIMEOUT_MS });
        } catch {
            continue;
        }
        const posted = page
            .waitForResponse(
                (response) =>
                    response.url().endsWith("/api/v1/chat") &&
                    response.request().method() === "POST",
                { timeout: LONG_TIMEOUT_MS },
            )
            .catch(() => null);
        await send.click().catch(() => {});
        const response = await posted;
        if (!response) continue;
        const body = (await response.json().catch(() => ({}))) as { runId?: string };
        if (body.runId) return body.runId;
    }
    throw new Error("chat send never returned a runId (POST /api/v1/chat)");
}

/** Approve the pending approval card (approval-specific testids only). */
export async function approveCard(page: Page): Promise<void> {
    const card = page
        .locator('[data-testid="approval-approve"], [data-testid="approval-allow-session"]')
        .first();
    await expect(card, "approval card").toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await card.click();
    await expect(card).toBeHidden({ timeout: LONG_TIMEOUT_MS });
}

/** Poll the host file until the approved tool write lands (or time out). */
export async function awaitHostFile(
    filePath: string,
    expected: string,
    timeoutMs = 60000,
): Promise<void> {
    await expect
        .poll(
            () => {
                try {
                    return readFileSync(filePath, "utf8");
                } catch {
                    return "";
                }
            },
            {
                message: `expected ${filePath} to contain the tool-written content`,
                timeout: timeoutMs,
                intervals: [500, 1000, 2000],
            },
        )
        .toContain(expected);
}

// ── Spec ────────────────────────────────────────────────────────────────────
