// timeout-exempt: long E2E step(s) run at LONG_TIMEOUT_MS (default 30 s)
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import path from "node:path";
import { generateE2EPassword } from "./helpers/password";
import { ensureWorkspace } from "./helpers/workspace";
import {
    createSessionWithPrincipal,
    provisionWorkspaceAgentPrincipal,
} from "./helpers/agent-principal";
import { test, expect } from "@playwright/test";
import { LONG_TIMEOUT_MS } from "../timeouts";
import { openDockPanel } from "../helpers/dock";
import {
    CP_URL,
    HOST_ROOT,
    LLM_MODE,
    EVIDENCE_DIR,
    BASELINE_FILE,
    BASELINE_CONTENT,
    listSliceRefs,
    sendChat,
    openWorkspace,
    latestMarker,
    awaitPreviousRunSettled,
    currentRunId,
} from "./helpers/checkpoint-rollback-git";
import {
    awaitChatRunTerminal,
    checkpointView,
    workspaceCheckpointList,
    awaitCheckpointCaptured,
    previewRevert,
    executeRevert,
    beginApprovalRun,
    approveModal,
    awaitHostFile,
    writeFileRunThroughUi,
    revertThroughUi,
} from "./helpers/checkpoint-rollback-ui";
import { rollbackState } from "./helpers/checkpoint-rollback-state";

test.describe("@host PLAN-0328 M3 checkpoint rollback (real Runtime + CP)", () => {
    test.describe.configure({ mode: "serial" });

    let sharedAuth: string,
        sharedWs: string,
        sharedHeaders: Record<string, string>,
        hostDir: string;

    test.beforeAll(async ({ request }) => {
        const password = process.env.XIHE_E2E_PASSWORD ?? generateE2EPassword();
        const reg = await request.post(`${CP_URL}/api/v1/auth/register`, {
            data: {
                email: `checkpoint-rollback-${Date.now()}@test.com`,
                password,
                name: "CheckpointRollback",
            },
        });
        expect([200, 201], `register failed: ${reg.status()} ${await reg.text()}`).toContain(
            reg.status(),
        );
        const auth = (await reg.json()) as { accessToken: string; workspaceId: string };
        // registration no longer creates a workspace; create one explicitly.
        auth.workspaceId = await ensureWorkspace(request, auth.accessToken);
        sharedAuth = auth.accessToken;
        sharedWs = auth.workspaceId;
        rollbackState.agentBindingWorkspaceId = auth.workspaceId;
        sharedHeaders = {
            Authorization: `Bearer ${auth.accessToken}`,
            "Content-Type": "application/json",
        };
        hostDir = path.join(HOST_ROOT, sharedWs);
        // a chat Session requires a bound Agent principal.
        const principalId = await provisionWorkspaceAgentPrincipal(
            request,
            { accessToken: sharedAuth, workspaceId: sharedWs },
            { name: "checkpointRollback", actions: ["read", "write"] },
        );
        rollbackState.rollbackSessionId = await createSessionWithPrincipal(
            request,
            { accessToken: sharedAuth, workspaceId: sharedWs },
            { principalId, title: "checkpointRollback" },
        );
    });

    test("W: materialize the workspace and establish the C0 slice baseline", async ({
        request,
    }) => {
        mkdirSync(hostDir, { recursive: true });
        writeFileSync(path.join(hostDir, BASELINE_FILE), BASELINE_CONTENT);

        const response = await request.post(`${CP_URL}/api/v1/workspaces/${sharedWs}/materialize`, {
            headers: sharedHeaders,
        });
        expect(
            [200, 202],
            `materialize failed: ${response.status()} ${await response.text()}`,
        ).toContain(response.status());
        await expect
            .poll(() => listSliceRefs(sharedWs).length, {
                message: "C0 baseline slice ref must appear before rollback scenarios",
                timeout: LONG_TIMEOUT_MS,
                intervals: [1000, 2000, 3000],
            })
            .toBeGreaterThan(0);
        expect(existsSync(path.join(hostDir, BASELINE_FILE))).toBe(true);
    });

    // S1 ─ L1 write_file happy path ────────────────────────────────────────────
    test("S1: write_file capture previews without contents and restores through the UI", async ({
        page,
        request,
    }) => {
        test.skip(LLM_MODE !== "write_file", "requires XIHE_E2E_LLM_MODE=write_file");
        mkdirSync(EVIDENCE_DIR, { recursive: true });
        const nonce = Date.now(),
            fileName = `s1-note-${nonce}.md`;
        const content = `S1-ROW-${nonce}-preview-payloads-must-not-carry-this-content`;

        await openWorkspace(page, sharedAuth, sharedWs);
        const flow = await writeFileRunThroughUi(
            page,
            request,
            sharedHeaders,
            sharedWs,
            hostDir,
            fileName,
            content,
        );
        expect(existsSync(flow.hostFile), "approved write_file lands on the host").toBe(true);

        // Request/persistence: the durable projection is the captured change set of exactly this file.
        const view = await checkpointView(request, sharedHeaders, sharedWs, flow.runId);
        expect(view.state).toBe("captured");
        expect(
            view.changedCount,
            "only the run file is in the seal change set (xihe infra paths are excluded)",
        ).toBe(1);
        expect(view.changedFiles.map((file) => file.path)).toContain(fileName);
        expect(view.changedFiles.find((file) => file.path === fileName)?.status).toBe("A");

        const { previewBodies } = await revertThroughUi(page, flow, hostDir);
        await page.screenshot({
            scale: "css",
            path: path.join(EVIDENCE_DIR, "s1-reverted-marker.png"),
        });

        // Restoring the captured slice preserves its original file; the extra file created
        // immediately before the dialog was deleted by revertThroughUi.
        await expect.poll(() => existsSync(flow.hostFile), { timeout: LONG_TIMEOUT_MS }).toBe(true);
        const after = await checkpointView(request, sharedHeaders, sharedWs, flow.runId);
        expect(after.revert?.state).toBe("rolled_back");
        expect(after.revert?.counts?.deleted).toBe(1);
        expect(after.revert?.ref).toBeTruthy();

        // Payload purity: neither the API response nor the browser preview carries file contents.
        const apiPreview = await previewRevert(
            request,
            sharedHeaders,
            sharedWs,
            flow.view.sliceRef!,
        );
        // The second preview is legitimate (read-only) and still carries paths/counts only.
        expect(apiPreview.status).toBe(200);
        expect(JSON.stringify(apiPreview.body)).not.toContain(content);
        await expect
            .poll(() => previewBodies.length, { timeout: LONG_TIMEOUT_MS })
            .toBeGreaterThan(0);
        expect(
            previewBodies.join("\n"),
            "preview payloads carry no raw file contents",
        ).not.toContain(content);

        // The checkpoint row is the source of truth for the revert attempt.
        const persisted = await checkpointView(request, sharedHeaders, sharedWs, flow.runId);
        expect(persisted.revert?.attemptCount).toBe(1);
        expect(persisted.revert?.state).toBe("rolled_back");
    });

    // S2 ─ L2 exec/shell coverage ──────────────────────────────────────────────
    test("S2: shell-written change is part of the captured change set and the preview delete count", async ({
        page,
        request,
    }) => {
        test.skip(LLM_MODE !== "exec_command", "requires XIHE_E2E_LLM_MODE=exec_command");
        const fileName = `s2-shell-${Date.now()}.txt`,
            content = `S2-SHELL-${Date.now()}`;

        await openWorkspace(page, sharedAuth, sharedWs);
        const modal = await beginApprovalRun(
            page,
            request,
            sharedHeaders,
            sharedWs,
            `XIHE-E2E-EXEC echo ${content} > ${fileName}`,
        );
        const runId = await currentRunId(request, sharedHeaders, sharedWs);
        await approveModal(modal);
        const hostFile = path.join(hostDir, fileName);
        await awaitHostFile(hostFile, content);
        const status = await awaitChatRunTerminal(request, sharedHeaders, runId);
        expect(status).toBe("succeeded");

        // L2: the shell write is inside the same shadow checkpoint (no per-tool manifest).
        const view = await awaitCheckpointCaptured(request, sharedHeaders, sharedWs, runId);
        expect(view.changedCount, "the shell-created file is the only change").toBe(1);
        expect(view.changedFiles.map((file) => file.path)).toContain(fileName);

        const preview = await previewRevert(request, sharedHeaders, sharedWs, view.sliceRef!);
        expect(preview.status).toBe(200);
        expect(preview.body.counts.delete, "a run-created file is deleted on revert").toBe(1);
        expect(preview.body.entries.find((entry) => entry.path === fileName)?.action).toBe(
            "delete",
        );

        const revert = await executeRevert(request, sharedHeaders, sharedWs, view.sliceRef!);
        expect(revert.status).toBe(200);
        expect(revert.body.counts.deleted).toBe(1);
        expect(revert.body.counts.failed).toBe(0);
        await expect.poll(() => existsSync(hostFile), { timeout: LONG_TIMEOUT_MS }).toBe(false);
    });

    // S3 ─ post-slice edits ────────────────────────────────────────────────────
    test("S3: post-slice edits are listed and the target slice is restored explicitly", async ({
        page,
        request,
    }) => {
        test.skip(LLM_MODE !== "write_file", "requires XIHE_E2E_LLM_MODE=write_file");
        mkdirSync(EVIDENCE_DIR, { recursive: true });
        const nonce = Date.now(),
            fileName = `s3-conflict-${nonce}.md`,
            agentContent = `S3-AGENT-${nonce}`;
        const userContent = `S3-USER-EDIT-${nonce} replaced by the target slice`;

        await openWorkspace(page, sharedAuth, sharedWs);
        const flow = await writeFileRunThroughUi(
            page,
            request,
            sharedHeaders,
            sharedWs,
            hostDir,
            fileName,
            agentContent,
        );

        // Mutate the file through the UI file panel (code panel → tree → markdown source → save).
        // No reload: the workspace chat keeps the live timeline (persisted history is not hydrated
        // on this surface, so a reload would drop the run's marker — reported product gap).
        const treeRefresh = page.getByTestId("workspace-file-refresh").first();
        if (await treeRefresh.isVisible().catch(() => false)) await treeRefresh.click();
        // 代码面板入口 = 行尾开合图标 → 右栏「+」→ 选「代码」。
        await openDockPanel(page, "code");
        await expect(page.getByTestId("workspace-aux-panel")).toBeVisible();
        const fileButton = page.getByRole("button", { name: fileName, exact: true });
        await expect(fileButton).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await fileButton.click();
        // 旧 textarea（workspace-markdown-source）随 CM6 编辑器退役（314146d12）。
        // MarkdownEditor 默认就是源码态（`showSource = ref(true)`），内容在 contenteditable 的
        // `.cm-content` 里；容器没有 testid，按产品面板（workspace-aux-panel）收窄（同 mock
        // full-ui-domain.spec.ts 的 workspace 编辑器既有口径）。
        const markdownSource = page.getByTestId("workspace-aux-panel").locator(".cm-content");
        await expect(markdownSource).toHaveAttribute("contenteditable", "true");
        await markdownSource.click();
        await page.keyboard.press("Control+A");
        await page.keyboard.type(userContent);
        await page.getByRole("button", { name: "保存", exact: true }).click();
        await expect(page.getByRole("button", { name: "已保存", exact: true })).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });

        // Preview via the timeline entry: the post-slice edit is listed as a restore action.
        const marker = latestMarker(page);
        await expect(marker).toHaveAttribute("data-checkpoint-kind", "captured", {
            timeout: LONG_TIMEOUT_MS,
        });
        await marker.getByTestId("run-checkpoint-revert-entry").click();
        await expect(page.getByTestId("checkpoint-dialog")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await expect(page.getByTestId("revert-preview-type-conflict-count")).toHaveText("0");
        await expect(page.getByTestId("revert-preview-restore-count")).toHaveText("1");
        await expect(page.getByTestId("revert-preview-paths")).toContainText(fileName);
        await page.screenshot({
            scale: "css",
            path: path.join(EVIDENCE_DIR, "s3-conflict-preview.png"),
        });

        const confirm = page.getByTestId("revert-preview-confirm");
        await expect(confirm).toBeEnabled();
        await confirm.click();
        await expect(page.getByTestId("revert-result-counts")).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await expect(page.getByTestId("revert-result-group-restored")).toContainText(fileName);
        await page.getByTestId("revert-result-dismiss").click();

        // The target slice content replaces the post-slice edit.
        expect(readFileSync(flow.hostFile, "utf8")).toContain(agentContent);
        const after = await checkpointView(request, sharedHeaders, sharedWs, flow.runId);
        expect(after.revert?.counts?.restored).toBe(1);
    });

    // S4 ─ non-git workspace ───────────────────────────────────────────────────
    test("S4: non-git workspace has no user repo, keeps the shadow outside and reruns the S1 flow", async ({
        page,
        request,
    }) => {
        test.skip(LLM_MODE !== "write_file", "requires XIHE_E2E_LLM_MODE=write_file");
        // the shadow checkpoint works on a plain directory — no `.git` is created in the workspace.
        expect(existsSync(path.join(hostDir, ".git")), "non-git workspace has no user repo").toBe(
            false,
        );

        const nonce = Date.now(),
            fileName = `s4-nongit-${nonce}.md`,
            content = `S4-ROW-${nonce}-non-git-workspace`;
        await openWorkspace(page, sharedAuth, sharedWs);
        const flow = await writeFileRunThroughUi(
            page,
            request,
            sharedHeaders,
            sharedWs,
            hostDir,
            fileName,
            content,
        );
        expect(existsSync(path.join(hostDir, ".git")), "still no user repo after the run").toBe(
            false,
        );
        // Isolation positive control: the object store lives outside the work tree (spec §6.1).
        expect(
            existsSync(path.join(HOST_ROOT, ".xihe-shadow", `${sharedWs}.git`)),
            "shadow lives under hostRoot/.xihe-shadow",
        ).toBe(true);

        const { previewBodies } = await revertThroughUi(page, flow, hostDir);
        expect(previewBodies.join("\n")).not.toContain(content);
        await expect.poll(() => existsSync(flow.hostFile), { timeout: LONG_TIMEOUT_MS }).toBe(true);
        const after = await checkpointView(request, sharedHeaders, sharedWs, flow.runId);
        expect(after.revert?.state).toBe("rolled_back");
    });

    // S5 ─ no captured slice ───────────────────────────────────────────────────
    test("S5: a read-only run has no slice row and an unknown slice is rejected", async ({
        page,
        request,
    }) => {
        test.skip(LLM_MODE !== "read_file", "requires XIHE_E2E_LLM_MODE=read_file");
        // Seed a real host file for the read tool (no CP registry needed for tool reads).
        mkdirSync(hostDir, { recursive: true });
        const seeded = `s5-seed-${Date.now()}.md`;
        writeFileSync(path.join(hostDir, seeded), "seed content for the read-only run\n");

        await openWorkspace(page, sharedAuth, sharedWs);
        await awaitPreviousRunSettled(request, sharedHeaders, sharedWs);
        await sendChat(page, request, sharedHeaders, `XIHE-E2E-READ ${seeded}`);
        const runId = await currentRunId(request, sharedHeaders, sharedWs);
        // read_file is auto-allowed: no approval modal may appear, the run goes straight to terminal.
        const status = await awaitChatRunTerminal(request, sharedHeaders, runId);
        expect(status).toBe("succeeded");

        const rows = await workspaceCheckpointList(request, sharedHeaders, sharedWs);
        expect(
            rows.find((row) => row.sourceRunId === runId),
            "read-only run has no captured slice row",
        ).toBeUndefined();
        const missingSliceRef = "refs/xihe/slices/0-0000000000000000000000000000000000000000";
        const preview = await previewRevert(request, sharedHeaders, sharedWs, missingSliceRef);
        expect(preview.status).toBe(409);
        expect(preview.body.code).toBe("CHECKPOINT_NOT_AVAILABLE");
        expect(preview.body.detail).toContain("MISSING");
        const revert = await executeRevert(request, sharedHeaders, sharedWs, missingSliceRef);
        expect(revert.status).toBe(409);
        expect(revert.body.code).toBe("CHECKPOINT_NOT_AVAILABLE");

        // Visible result: the timeline stays honest — no restore entry for this run.
        // Asserted on the live timeline (a reload would drop it — workspace chat does not hydrate
        // persisted messages; reported product gap).
        const marker = page
            .locator('[data-testid="run-checkpoint-marker"][data-checkpoint-kind="degraded"]')
            .last();
        await expect(marker).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        await expect(marker.getByTestId("run-checkpoint-unavailable")).toBeVisible();
        await expect(page.getByTestId("run-checkpoint-revert-entry")).toHaveCount(0);
    });

    // S6 ─ concurrency / idempotency ───────────────────────────────────────────
    test("S6: revert during an active run is rejected; back-to-back executes are idempotent", async ({
        page,
        request,
    }) => {
        test.skip(LLM_MODE !== "write_file", "requires XIHE_E2E_LLM_MODE=write_file");
        const nonce = Date.now(),
            fileName = `s6-idem-${nonce}.md`,
            content = `S6-ROW-${nonce}`;

        await openWorkspace(page, sharedAuth, sharedWs);
        const modal = await beginApprovalRun(
            page,
            request,
            sharedHeaders,
            sharedWs,
            `XIHE-E2E-WRITE ${fileName} ${content}`,
        );
        const runId = await currentRunId(request, sharedHeaders, sharedWs);

        // The run is awaiting approval (non-terminal): both revert routes must refuse.
        const activeSliceRef = "refs/xihe/slices/0-0000000000000000000000000000000000000000";
        const activePreview = await previewRevert(request, sharedHeaders, sharedWs, activeSliceRef);
        expect(activePreview.status, "revert during an active run is rejected").toBe(409);
        expect(activePreview.body.code).toBe("RUN_ACTIVE");
        const activeExecute = await executeRevert(request, sharedHeaders, sharedWs, activeSliceRef);
        expect(activeExecute.status).toBe(409);
        expect(activeExecute.body.code).toBe("RUN_ACTIVE");

        await approveModal(modal);
        const hostFile = path.join(hostDir, fileName);
        await awaitHostFile(hostFile, content);
        expect(await awaitChatRunTerminal(request, sharedHeaders, runId)).toBe("succeeded");
        const view = await awaitCheckpointCaptured(request, sharedHeaders, sharedWs, runId);

        // Two sequential executes exercise idempotency. Reverting to the captured slice
        // preserves the captured run file and deletes a later edit (same semantics as S1).
        const extraFile = path.join(hostDir, `s6-extra-${nonce}.md`);
        writeFileSync(extraFile, `S6-EXTRA-${nonce}\n`);
        const first = await executeRevert(request, sharedHeaders, sharedWs, view.sliceRef!);
        expect(first.status).toBe(200);
        expect(first.body.counts.deleted).toBe(1);
        expect(first.body.counts.failed).toBe(0);
        const second = await executeRevert(request, sharedHeaders, sharedWs, view.sliceRef!);
        expect(second.status).toBe(200);
        expect(second.body.counts.restored).toBe(0);
        expect(second.body.counts.deleted).toBe(0);
        expect(second.body.counts.failed).toBe(0);
        expect(second.body.suspects).toEqual([]);

        // Persistence: the projection carries the last (noop) summary; the captured run
        // file stays, the post-capture edit is gone.
        const after = await checkpointView(request, sharedHeaders, sharedWs, runId);
        expect(after.revert?.state).toBe("rolled_back");
        expect(after.revert?.attemptCount).toBe(2);
        expect(existsSync(hostFile), "the captured run file is preserved").toBe(true);
        expect(existsSync(extraFile), "the post-capture edit is deleted").toBe(false);

        // Final state is stable across a re-read.
        const stable = await checkpointView(request, sharedHeaders, sharedWs, runId);
        expect(stable).toEqual(after);
        expect(existsSync(hostFile)).toBe(true);
        expect(existsSync(extraFile)).toBe(false);
    });

    // S7 ─ dual diff separation ────────────────────────────────────────────────
    test("S7: slice timeline and pending-commit render as separate views with the difference copy", async ({
        page,
        request,
    }) => {
        test.skip(LLM_MODE !== "write_file", "requires XIHE_E2E_LLM_MODE=write_file");
        const nonce = Date.now(),
            repoFile = `repo-tracked-${nonce}.txt`,
            runFile = `run-created-${nonce}.txt`;
        const content = `S7-ROW-${nonce}`;

        // User repository fixture (real host git, same workspace); S7 is ordered after S4's non-git check.
        mkdirSync(hostDir, { recursive: true });
        const git = (args: string[]) => {
            const result = spawnSync("git", ["-c", "core.autocrlf=false", ...args], {
                cwd: hostDir,
                encoding: "utf8",
            });
            expect(result.status, `git ${args.join(" ")} stderr=${result.stderr}`).toBe(0);
        };
        git(["init"]);
        git(["config", "user.name", "checkpoint-e2e"]);
        git(["config", "user.email", "checkpoint-e2e@test.local"]);
        writeFileSync(path.join(hostDir, repoFile), "committed baseline\n");
        git(["add", "--", repoFile]);
        git(["commit", "--no-gpg-sign", "-m", "init"]);

        await openWorkspace(page, sharedAuth, sharedWs);
        // The capture change set diffs against the previous slice, so a file created
        // after it (repoFile) would otherwise count as this Run's change. Bake the
        // committed repo file into the baseline slice with a preliminary run first.
        const baselineFile = `s7-baseline-${nonce}.txt`;
        await writeFileRunThroughUi(
            page,
            request,
            sharedHeaders,
            sharedWs,
            hostDir,
            baselineFile,
            `S7-BASE-${nonce}`,
        );
        const flow = await writeFileRunThroughUi(
            page,
            request,
            sharedHeaders,
            sharedWs,
            hostDir,
            runFile,
            content,
        );

        // A manual edit after the run: present in `待提交`, absent from `本轮变更`.
        writeFileSync(
            path.join(hostDir, repoFile),
            "committed baseline\nuser edit after the run\n",
        );

        await openDockPanel(page, "changes");
        const panel = page.getByTestId("workspace-changes-panel");
        await expect(panel).toBeVisible();

        // Slice timeline: authoritative workspace projection of the latest capture.
        await panel.getByTestId(`workspace-checkpoint-select-${flow.view.id}`).click();
        await expect(panel.getByTestId("workspace-checkpoint-timeline")).toContainText(
            String(flow.view.changedCount),
            { timeout: LONG_TIMEOUT_MS },
        );
        const runList = panel.getByTestId("workspace-checkpoint-files");
        await expect(runList).toContainText(runFile);
        await expect(runList).not.toContainText(repoFile);
        await expect(panel.getByTestId("workspace-diff-difference-note")).toContainText(
            "可能不一致",
        );

        // Pending-commit tab: user git status only — never merged with the shadow diff.
        await panel.getByTestId("workspace-diff-tab-pending").click();
        await expect(panel.getByTestId("workspace-diff-tab-pending")).toHaveAttribute(
            "aria-selected",
            "true",
        );
        await expect(panel.getByTestId("workspace-diff-tab-timeline")).toHaveAttribute(
            "aria-selected",
            "false",
        );
        const pendingList = panel.getByTestId("workspace-diff-pending-list");
        await expect(pendingList).toContainText(repoFile);
        await expect(pendingList).toContainText(runFile);
        await expect(panel.getByTestId("workspace-diff-difference-note")).toBeVisible();
    });
});
