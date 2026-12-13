/**
 * checkpoint rollback 夹具的发送 / 审批 / 回滚 UI 步骤。
 *
 * <p>由 `checkpoint-rollback.spec.ts` 拆分而来。
 */
import { existsSync, readFileSync, writeFileSync } from "node:fs";
import path from "node:path";
import { expect, type APIRequestContext, type Locator, type Page } from "@playwright/test";
import { LONG_TIMEOUT_MS } from "../../timeouts";
import {
    CP_URL,
    TERMINAL_RUN_PATTERN,
    type CheckpointView,
    type RevertPreviewBody,
    type RevertResultBody,
    type ProblemBody,
    type WriteFlow,
    sendChat,
    latestMarker,
    awaitPreviousRunSettled,
    currentRunId,
} from "./checkpoint-rollback-git";

export async function awaitChatRunTerminal(
    request: APIRequestContext,
    headers: Record<string, string>,
    runId: string,
): Promise<string> {
    await expect
        .poll(
            async () => {
                const res = await request.get(`${CP_URL}/api/v1/chat/runs/${runId}`, { headers });
                const body = (await res.json()) as { status?: string };
                return body.status ?? "unknown";
            },
            { timeout: LONG_TIMEOUT_MS, intervals: [2000] },
        )
        .toMatch(TERMINAL_RUN_PATTERN);
    const res = await request.get(`${CP_URL}/api/v1/chat/runs/${runId}`, { headers });
    return ((await res.json()) as { status: string }).status;
}

export async function checkpointView(
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
    runId: string,
): Promise<CheckpointView> {
    const rows = await workspaceCheckpointList(request, headers, workspaceId);
    const view = rows.find((row) => row.sourceRunId === runId);
    if (!view) throw new Error(`no workspace checkpoint for run ${runId}`);
    return view;
}

export async function workspaceCheckpointList(
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
): Promise<CheckpointView[]> {
    const res = await request.get(`${CP_URL}/api/v1/workspaces/${workspaceId}/checkpoints`, {
        headers,
    });
    expect(res.ok(), `workspace checkpoint GET ${res.status()} ${await res.text()}`).toBeTruthy();
    return (await res.json()) as CheckpointView[];
}

/** Capture is asynchronous after the terminal transition — poll the durable workspace list. */
export async function awaitCheckpointCaptured(
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
    runId: string,
): Promise<CheckpointView> {
    let view: CheckpointView | undefined;
    await expect
        .poll(
            async () => {
                const res = await request.get(
                    `${CP_URL}/api/v1/workspaces/${workspaceId}/checkpoints`,
                    { headers },
                );
                if (!res.ok()) return `http-${res.status()}`;
                const rows = (await res.json()) as CheckpointView[];
                view = rows.find((row) => row.sourceRunId === runId);
                return view?.state ?? "missing";
            },
            { timeout: LONG_TIMEOUT_MS, intervals: [1000, 2000] },
        )
        .toBe("captured");
    if (!view) throw new Error(`checkpoint never became readable for run ${runId}`);
    return view;
}

export async function previewRevert(
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
    sliceRef: string,
): Promise<{ status: number; body: RevertPreviewBody & ProblemBody }> {
    const res = await request.post(
        `${CP_URL}/api/v1/workspaces/${workspaceId}/checkpoints/revert/preview`,
        { headers, data: { sliceRef } },
    );
    return { status: res.status(), body: (await res.json()) as RevertPreviewBody & ProblemBody };
}

export async function executeRevert(
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
    sliceRef: string,
    acknowledgeTypeChanges: string[] = [],
): Promise<{ status: number; body: RevertResultBody & ProblemBody }> {
    const res = await request.post(
        `${CP_URL}/api/v1/workspaces/${workspaceId}/checkpoints/revert`,
        { headers, data: { sliceRef, acknowledgeTypeChanges } },
    );
    return { status: res.status(), body: (await res.json()) as RevertResultBody & ProblemBody };
}

// ── Run drivers ─────────────────────────────────────────────────────────────

/** Gate on the previous run, send the marker message and wait for the approval modal. */
export async function beginApprovalRun(
    page: Page,
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
    markerText: string,
): Promise<Locator> {
    await awaitPreviousRunSettled(request, headers, workspaceId);
    const modal = page.locator('[data-testid="modal-content"]');
    await sendChat(page, request, headers, markerText);
    await expect(modal, "approval modal").toBeVisible({ timeout: LONG_TIMEOUT_MS });
    return modal;
}

export async function approveModal(modal: Locator): Promise<void> {
    await modal.locator('[data-testid="approval-approve"]').click();
    await expect(modal).toBeHidden({ timeout: LONG_TIMEOUT_MS });
}

/** Poll the host file until the approved run's write is visible (or the writer times out). */
export async function awaitHostFile(hostFile: string, expected: string): Promise<void> {
    await expect
        .poll(
            () => {
                try {
                    return readFileSync(hostFile, "utf8");
                } catch {
                    return "";
                }
            },
            {
                message: `expected ${hostFile} to contain the approved content`,
                timeout: LONG_TIMEOUT_MS,
            },
        )
        .toContain(expected);
}

/** S1/S4 core: marker → approve → host file → terminal → captured workspace slice. */
export async function writeFileRunThroughUi(
    page: Page,
    request: APIRequestContext,
    headers: Record<string, string>,
    workspaceId: string,
    hostDir: string,
    fileName: string,
    content: string,
): Promise<WriteFlow> {
    const modal = await beginApprovalRun(
        page,
        request,
        headers,
        workspaceId,
        `XIHE-E2E-WRITE ${fileName} ${content}`,
    );
    const runId = await currentRunId(request, headers, workspaceId);
    await approveModal(modal);
    const hostFile = path.join(hostDir, fileName);
    await awaitHostFile(hostFile, content);
    const status = await awaitChatRunTerminal(request, headers, runId);
    expect(status, "run terminal status").toBe("succeeded");
    const view = await awaitCheckpointCaptured(request, headers, workspaceId, runId);
    return { runId, hostFile, view };
}

/**
 * S1/S4 shared UI revert: drives the preview dialog on the LIVE timeline marker (counts +
 * conservative default focus), executes and returns the visible markers to assert on.
 * `previewBodies` collects the raw preview responses so callers can prove payload purity.
 *
 * No page reload here: the workspace chat surface does not hydrate persisted messages on
 * load (only the Workspace Chat route does, ChatView.vue:64-118), so a reload drops the whole
 * timeline including the marker (reported as a product gap; see the batch evidence).
 */
export async function revertThroughUi(
    page: Page,
    flow: WriteFlow,
    hostDir: string,
): Promise<{ previewBodies: string[]; resultBodies: string[] }> {
    const previewBodies: string[] = [],
        resultBodies: string[] = [];
    page.on("response", (response) => {
        const url = response.url();
        if (url.includes("/checkpoints/revert/preview")) {
            void response
                .text()
                .then((body) => previewBodies.push(body))
                .catch(() => {});
        }
        if (url.endsWith("/checkpoints/revert")) {
            void response
                .text()
                .then((body) => resultBodies.push(body))
                .catch(() => {});
        }
    });
    const marker = latestMarker(page);
    await expect(marker).toHaveAttribute("data-checkpoint-kind", "captured", {
        timeout: LONG_TIMEOUT_MS,
    });
    await expect(marker.getByTestId("run-checkpoint-summary")).toContainText(
        String(flow.view.changedCount),
    );
    const extraFileName = `.xihe-checkpoint-extra-${Date.now()}.txt`,
        extraPath = path.join(hostDir, extraFileName);
    writeFileSync(extraPath, "this file must be deleted by restoring the captured slice\n");

    await marker.getByTestId("run-checkpoint-revert-entry").click();
    const dialog = page.getByTestId("checkpoint-dialog");
    await expect(dialog).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await expect(page.getByTestId("revert-preview-delete-count")).toHaveText(
        String(flow.view.changedCount),
    );
    await expect(page.getByTestId("revert-preview-restore-count")).toHaveText("0");
    await expect(page.getByTestId("revert-preview-type-conflict-count")).toHaveText("0");
    await expect(page.getByTestId("revert-preview-paths")).toContainText(extraFileName);
    // U2: the conservative default holds focus and no acknowledgement is required without conflicts.
    await expect(page.getByTestId("revert-preview-cancel")).toBeFocused();
    await expect(page.getByTestId("revert-preview-confirm")).toBeEnabled();

    await page.getByTestId("revert-preview-confirm").click();
    await expect(page.getByTestId("revert-result-counts")).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
    await expect(page.getByTestId("revert-result-group-deleted")).toContainText(extraFileName);
    await expect(page.getByTestId("revert-result-ref")).toContainText(flow.view.sliceRef ?? "");
    await page.getByTestId("revert-result-dismiss").click();
    await expect.poll(() => existsSync(extraPath)).toBe(false);

    await expect(
        page
            .locator('[data-testid="run-checkpoint-marker"][data-checkpoint-kind="captured"]')
            .last(),
    ).toBeVisible({ timeout: LONG_TIMEOUT_MS });
    await expect(page.getByTestId("run-checkpoint-reverted").last()).toContainText(
        "已恢复到该切片",
    );
    return { previewBodies, resultBodies };
}

// ── Spec ────────────────────────────────────────────────────────────────────
