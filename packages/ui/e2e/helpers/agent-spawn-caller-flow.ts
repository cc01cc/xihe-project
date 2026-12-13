/**
 * agent-spawn-caller：spawn 派发、审批续跑、子会话终态与清理（阶段二）。
 *
 * <p>由 `agent-spawn-caller.spec.ts` 拆分而来（阶段函数 + 显式 ctx）。
 */
import type { APIRequestContext, Page } from "@playwright/test";
import type { AgentSpawnCallerState } from "./agent-spawn-caller-setup";
import { expect, test } from "@playwright/test";
import { writeFile } from "node:fs/promises";
import { CP_URL, getRootBranchId, sendChat } from "../real/helpers/journey";
import { workspaceSessionPath } from "../../src/lib/routes";
import { LONG_TIMEOUT_MS } from "../timeouts";
import {
    FAKE_LLM_URL,
    queryIsolatedPostgres,
    requireUuid,
    scalarCount,
    sendSpawnMessage,
} from "./agent-spawn-caller-fixtures";

export async function runAgentSpawnCallerFlow(
    state: AgentSpawnCallerState,
    page: Page,
    request: APIRequestContext,
): Promise<void> {
    const {
        pageErrors,
        apiFailures,
        consoleErrorEvents,
        sessionRunsResponses,
        chatSessionRequests,
        browserHttpFailures,
        browserChatRequests,
        httpFailureCaptures,
        browserChatSubmissions,
        derivedStateResponses,
        workspaceId,
        workspaceHeaders,
        principalId,
        parentSessionId,
        parentSessionInitialTitle,
    } = state;

    let childReleaseNeeded = false;
    try {
        const token = `spawn-${Date.now().toString(36)}`,
            derivedResponsesBeforeSpawn = derivedStateResponses.length;
        childReleaseNeeded = true;
        await sendSpawnMessage(page, `XIHE-E2E-SPAWN ${token}`);
        const approvalModal = page.locator('[data-testid="modal-content"]');
        await expect(approvalModal, "spawn must use the existing MCP approval gate").toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await approvalModal.locator('[data-testid="approval-approve"]').click();
        await expect(approvalModal).toBeHidden({ timeout: LONG_TIMEOUT_MS });

        await expect
            .poll(
                async () => {
                    const stateResponse = await request.get(
                        `${FAKE_LLM_URL}/__test/spawn-child-state`,
                    );
                    if (!stateResponse.ok()) return -1;
                    return ((await stateResponse.json()) as { pending: number }).pending;
                },
                { timeout: LONG_TIMEOUT_MS, intervals: [250, 500, 1_000] },
            )
            .toBe(1);

        // The parent run and the spawn waiting link now come
        // from the Chat domain — no Operation row is involved.
        const parentRunsResponse = await request.get(
            `${CP_URL}/api/v1/chat/sessions/${parentSessionId}/runs?page=0&size=50`,
            { headers: workspaceHeaders },
        );
        expect(parentRunsResponse.ok(), await parentRunsResponse.text()).toBeTruthy();
        const parentRunsBody = (await parentRunsResponse.json()) as {
            runs?: Array<{ runId: string; origin: string; status: string }>;
        };
        const parentRunId = requireUuid(
            parentRunsBody.runs?.find((run) => run.origin === "user_submission")?.runId ?? "",
        );

        let childRunId = "",
            childSessionId = "";
        await expect
            .poll(
                () => {
                    const observed = derivedStateResponses
                        .slice(derivedResponsesBeforeSpawn)
                        .flatMap((item) =>
                            item.status === 200 ? (item.body.activeChildren ?? []) : [],
                        )[0];
                    if (!observed) return "";
                    childRunId = observed.runId;
                    childSessionId = observed.childSessionId;
                    return observed.runId;
                },
                { timeout: LONG_TIMEOUT_MS, intervals: [250, 500, 1_000] },
            )
            .not.toBe("");
        childRunId = requireUuid(childRunId);
        childSessionId = requireUuid(childSessionId);
        const childName = queryIsolatedPostgres(
            `SELECT title FROM sessions WHERE id = '${childSessionId}'::uuid`,
        );
        expect(childName).not.toBe("");

        // Durable waiting link, read from the child ChatRun row through the
        // session-runs endpoint (the same read surface ChatPanel uses after a refresh).
        await expect
            .poll(
                async () => {
                    const runsResponse = await request.get(
                        `${CP_URL}/api/v1/chat/sessions/${childSessionId}/runs?page=0&size=50`,
                        { headers: workspaceHeaders },
                    );
                    if (!runsResponse.ok()) return "";
                    const runsBody = (await runsResponse.json()) as {
                        runs?: Array<{
                            runId: string;
                            waitingOnRunId?: string | null;
                            waitingToolCallId?: string | null;
                        }>;
                    };
                    const childRun = runsBody.runs?.find((run) => run.runId === childRunId);
                    return childRun &&
                        childRun.waitingOnRunId === parentRunId &&
                        childRun.waitingToolCallId
                        ? childRun.waitingOnRunId
                        : "";
                },
                { timeout: LONG_TIMEOUT_MS, intervals: [250, 500, 1_000] },
            )
            .toBe(parentRunId);

        // Live (no reload): the projection must have populated the badge already.
        await expect(page.getByTestId("derived-active-child")).toContainText(childName);

        // Note: the ToolCallCard `tool-call-waiting-on` badge is fed
        // only by the live streaming store (the messages API returns no
        // toolCalls for this branch), so the durable waiting-link evidence is
        // the endpoint network/DOM assertions below, not the badge.

        // A reload while the child is still active forces the
        // panel's own mount path to rebuild the waiting projection from the
        // session-runs endpoint (refresh-recovery network + DOM evidence).
        await page.reload({ waitUntil: "load" });
        await expect(page.getByTestId("derived-active-child")).toContainText(childName, {
            timeout: LONG_TIMEOUT_MS,
        });
        // Diagnostic first: did the browser call the new endpoint at all?
        await expect
            .poll(() => chatSessionRequests.length, {
                timeout: LONG_TIMEOUT_MS,
                intervals: [250, 500, 1_000],
            })
            .toBeGreaterThan(0);
        expect(
            chatSessionRequests.some(
                (url) => new URL(url).pathname === `/api/v1/chat/sessions/${childSessionId}/runs`,
            ),
            JSON.stringify(chatSessionRequests, null, 2),
        ).toBeTruthy();
        await expect
            .poll(() => sessionRunsResponses.length, {
                timeout: LONG_TIMEOUT_MS,
                intervals: [250, 500, 1_000],
            })
            .toBeGreaterThan(0);
        expect(
            sessionRunsResponses.some(
                (response) =>
                    response.status === 200 &&
                    new URL(response.url).pathname ===
                        `/api/v1/chat/sessions/${childSessionId}/runs`,
            ),
            JSON.stringify(sessionRunsResponses, null, 2),
        ).toBeTruthy();

        expect(
            sessionRunsResponses.some((response) => {
                const body = response.body as {
                    runs?: Array<{ runId: string; waitingToolCallId?: string | null }>;
                } | null;
                return !!body?.runs?.some(
                    (run) => run.runId === childRunId && !!run.waitingToolCallId,
                );
            }),
            JSON.stringify(sessionRunsResponses, null, 2),
        ).toBeTruthy();
        const waitingOnScreenshot = test.info().outputPath("tool-call-waiting-on-active.png");
        await page.screenshot({ scale: "css", path: waitingOnScreenshot, fullPage: false });
        await test.info().attach("tool-call-waiting-on-active.png", {
            path: waitingOnScreenshot,
            contentType: "image/png",
        });

        await test.info().attach("child-run-waiting-link.json", {
            body: JSON.stringify(
                {
                    parentRunId,
                    childRunId,
                    childSessionId,
                    endpoint: "GET /api/v1/chat/sessions/{id}/runs",
                },
                null,
                2,
            ),
        });

        const childSessionResponse = await request.get(
            `${CP_URL}/api/v1/sessions/${childSessionId}`,
            {
                headers: workspaceHeaders,
            },
        );
        expect(childSessionResponse.ok(), await childSessionResponse.text()).toBeTruthy();
        const childSession = (await childSessionResponse.json()) as {
            id: string;
            workspaceId: string;
            agentPrincipalId: string;
        };
        expect(childSession).toMatchObject({
            id: childSessionId,
            workspaceId,
            agentPrincipalId: principalId,
        });
        expect(
            scalarCount(
                `SELECT count(*) FROM sessions WHERE id = '${childSessionId}'::uuid ` +
                    `AND spawned_from_run_id = '${parentRunId}'::uuid AND kind = 'spawn'`,
            ),
        ).toBe(1);
        expect(
            scalarCount(
                `SELECT count(*) FROM audit_logs WHERE action = 'agent_spawn_created' AND resource_id = '${childSessionId}'`,
            ),
        ).toBe(1);

        const parentAssistant = page.locator('[data-slot="message"][data-align="start"]').last();
        await expect(parentAssistant).toContainText("SPAWN_PARENT_DONE child dispatched", {
            timeout: LONG_TIMEOUT_MS,
        });
        const parentRunStatus = queryIsolatedPostgres(
            `SELECT status FROM chat_runs WHERE id = '${parentRunId}'::uuid`,
        );
        expect(parentRunStatus).toBe("succeeded");

        const derivedResponsesBeforeTerminal = derivedStateResponses.length;
        const releaseResponse = await request.post(`${FAKE_LLM_URL}/__test/release-spawn-child`);
        expect(releaseResponse.ok(), await releaseResponse.text()).toBeTruthy();
        expect(((await releaseResponse.json()) as { released: number }).released).toBe(1);
        childReleaseNeeded = false;

        await expect
            .poll(
                async () =>
                    queryIsolatedPostgres(
                        `SELECT status FROM chat_runs WHERE id = '${childRunId}'::uuid`,
                    ),
                { timeout: LONG_TIMEOUT_MS, intervals: [250, 500, 1_000] },
            )
            .toBe("succeeded");
        await expect
            .poll(
                () =>
                    derivedStateResponses
                        .slice(derivedResponsesBeforeTerminal)
                        .some(
                            (item) =>
                                item.status === 200 &&
                                item.body.terminalNotices?.some(
                                    (notice) =>
                                        notice.runId === childRunId && notice.state === "success",
                                ),
                        ),
                { timeout: LONG_TIMEOUT_MS, intervals: [250, 500, 1_000] },
            )
            .toBeTruthy();
        await expect(page.getByTestId("derived-terminal-notice")).toContainText(childName);
        await expect(page.getByTestId("derived-active-child")).toHaveCount(0);
        await expect(page.getByTestId("tool-call-waiting-on")).toHaveCount(0);
        const terminalScreenshotPath = test.info().outputPath("derived-state-terminal-visible.png");
        await page.screenshot({ scale: "css", path: terminalScreenshotPath, fullPage: false });
        await test.info().attach("derived-state-terminal-visible.png", {
            path: terminalScreenshotPath,
            contentType: "image/png",
        });

        const derivedResponsesBeforeReconnect = derivedStateResponses.length;
        await page.goto(`/workbench/${workspaceId}`, { waitUntil: "load" });
        await page.goto(workspaceSessionPath(workspaceId, parentSessionId), { waitUntil: "load" });
        await expect(page.getByTestId("derived-terminal-notice")).toContainText(childName);
        await expect
            .poll(
                () =>
                    derivedStateResponses
                        .slice(derivedResponsesBeforeReconnect)
                        .some(
                            (item) =>
                                item.status === 200 &&
                                item.body.terminalNotices?.some(
                                    (notice) => notice.runId === childRunId,
                                ),
                        ),
                { timeout: LONG_TIMEOUT_MS, intervals: [250, 500, 1_000] },
            )
            .toBeTruthy();

        const derivedResponsesBeforeReload = derivedStateResponses.length;
        await page.reload({ waitUntil: "load" });
        await expect(page.getByTestId("derived-terminal-notice")).toContainText(childName);
        await expect
            .poll(
                () =>
                    derivedStateResponses
                        .slice(derivedResponsesBeforeReload)
                        .some(
                            (item) =>
                                item.status === 200 &&
                                item.body.terminalNotices?.some(
                                    (notice) => notice.runId === childRunId,
                                ),
                        ),
                { timeout: LONG_TIMEOUT_MS, intervals: [250, 500, 1_000] },
            )
            .toBeTruthy();

        // Child terminal settles the waiting link on the child ChatRun itself.
        await expect
            .poll(
                async () => {
                    const runsResponse = await request.get(
                        `${CP_URL}/api/v1/chat/sessions/${childSessionId}/runs?page=0&size=50`,
                        { headers: workspaceHeaders },
                    );
                    if (!runsResponse.ok()) return "unavailable";
                    const runsBody = (await runsResponse.json()) as {
                        runs?: Array<{ runId: string; waitingOnRunId?: string | null }>;
                    };
                    return (
                        runsBody.runs?.find((run) => run.runId === childRunId)?.waitingOnRunId ??
                        null
                    );
                },
                { timeout: LONG_TIMEOUT_MS, intervals: [250, 500, 1_000] },
            )
            .toBe(null);

        const childBranchId = await getRootBranchId(request, childSessionId, workspaceHeaders);
        const childMessagesResponse = await request.get(
            `${CP_URL}/api/v1/sessions/${childSessionId}/messages?branchId=${childBranchId}`,
            { headers: workspaceHeaders },
        );
        expect(childMessagesResponse.ok(), await childMessagesResponse.text()).toBeTruthy();
        const childMessages = (await childMessagesResponse.json()) as Array<{
            role?: string;
            content?: string;
        }>;
        expect(
            childMessages.some(
                (message) =>
                    typeof message.role === "string" &&
                    message.role.toLowerCase() === "assistant" &&
                    message.content?.includes("SPAWN_CHILD_DONE"),
            ),
        ).toBe(true);

        const pendingInboxId = requireUuid(
            queryIsolatedPostgres(
                `SELECT id FROM inbox WHERE to_session_id = '${parentSessionId}'::uuid AND injected_run_id IS NULL`,
            ),
        );
        const parentRunsBeforeClaim = scalarCount(
            `SELECT count(*) FROM chat_runs WHERE session_id = '${parentSessionId}'::uuid`,
        );
        const parentInvocationsBeforeClaim = scalarCount(
            `SELECT count(*) FROM mcp_invocations WHERE session_id = '${parentSessionId}'::uuid`,
        );
        const submissionsBeforeClaim = browserChatSubmissions.length;
        await sendChat(page, `Acknowledge completed child ${token}`);
        await expect.poll(() => browserChatSubmissions.length).toBe(submissionsBeforeClaim + 1);

        const claimSubmission = browserChatSubmissions.at(-1);
        expect(claimSubmission?.idempotencyKey).toMatch(/^[0-9a-f-]{36}$/i);
        expect(claimSubmission?.body).not.toBe("");
        const claimBody = JSON.parse(claimSubmission!.body) as { sessionId?: string };
        expect(claimBody.sessionId).toBe(parentSessionId);
        await expect
            .poll(
                () =>
                    scalarCount(
                        `SELECT count(*) FROM chat_runs WHERE session_id = '${parentSessionId}'::uuid`,
                    ),
                { timeout: LONG_TIMEOUT_MS, intervals: [100, 250, 500] },
            )
            .toBe(parentRunsBeforeClaim + 1);

        const claimRunId = requireUuid(
            queryIsolatedPostgres(
                `SELECT id FROM chat_runs WHERE session_id = '${parentSessionId}'::uuid ORDER BY created_at DESC LIMIT 1`,
            ),
        );
        const claimedRunId = () =>
            queryIsolatedPostgres(
                `SELECT injected_run_id FROM inbox WHERE id = '${pendingInboxId}'::uuid`,
            );
        await expect
            .poll(claimedRunId, { timeout: LONG_TIMEOUT_MS, intervals: [100, 250, 500] })
            .toBe(claimRunId);
        expect((claimBody as { branchId?: string }).branchId).toBeTruthy();

        const replayResponse = await request.post(`${CP_URL}/api/v1/chat`, {
            headers: {
                ...workspaceHeaders,
                "Content-Type": "application/json",
                "Idempotency-Key": claimSubmission!.idempotencyKey!,
            },
            data: claimSubmission!.body,
        });
        expect(replayResponse.status(), await replayResponse.text()).toBe(202);
        const replay = (await replayResponse.json()) as { runId?: string; operationId?: string };
        expect(replay.runId).toBe(claimRunId);
        // Idempotent replay must not create another durable invocation.
        expect(replay.operationId).toBeUndefined();
        expect(
            scalarCount(
                `SELECT count(*) FROM chat_runs WHERE session_id = '${parentSessionId}'::uuid`,
            ),
        ).toBe(parentRunsBeforeClaim + 1);
        expect(claimedRunId()).toBe(claimRunId);
        expect(
            scalarCount(
                `SELECT count(*) FROM mcp_invocations WHERE session_id = '${parentSessionId}'::uuid`,
            ),
        ).toBe(parentInvocationsBeforeClaim);

        await expect
            .poll(
                () =>
                    queryIsolatedPostgres(
                        `SELECT status FROM chat_runs WHERE id = '${claimRunId}'::uuid`,
                    ),
                { timeout: LONG_TIMEOUT_MS, intervals: [250, 500, 1_000] },
            )
            .toBe("succeeded");
        await expect(page.getByText("SPAWN_CHILD_READY", { exact: true })).toBeVisible();
        const inboxClaimScreenshotPath = test.info().outputPath("inbox-claim-run-completed.png");
        await page.screenshot({ scale: "css", path: inboxClaimScreenshotPath, fullPage: false });
        await test.info().attach("inbox-claim-run-completed.png", {
            path: inboxClaimScreenshotPath,
            contentType: "image/png",
        });

        const claimReplayEvidencePath = test.info().outputPath("inbox-claim-replay.json");
        await writeFile(
            claimReplayEvidencePath,
            JSON.stringify(
                {
                    parentSessionId,
                    childSessionId,
                    childRunId,
                    inboxId: pendingInboxId,
                    claimRunId,
                    replayRunId: replay.runId,
                    inboxInjectedRunId: claimedRunId(),
                    runCount: scalarCount(
                        `SELECT count(*) FROM chat_runs WHERE session_id = '${parentSessionId}'::uuid`,
                    ),
                    mcpInvocationCount: scalarCount(
                        `SELECT count(*) FROM mcp_invocations WHERE session_id = '${parentSessionId}'::uuid`,
                    ),
                },
                null,
                2,
            ),
        );
        await test.info().attach("inbox-claim-replay.json", {
            path: claimReplayEvidencePath,
            contentType: "application/json",
        });

        // CP's `SessionTitleDeriver` rewrites the title from the first user message,
        // so the title captured at creation time is stale by now. Read the derived title back
        // by session id (the same `sessions.title` the sidebar renders) instead of pinning a
        // literal, then locate the parent row by that derived title and assert it is the row
        // carrying `aria-current` — the child must not steal the highlight.
        await expect
            .poll(
                () =>
                    queryIsolatedPostgres(
                        `SELECT title FROM sessions WHERE id = '${parentSessionId}'::uuid`,
                    ),
                { timeout: LONG_TIMEOUT_MS, intervals: [250, 500, 1_000] },
            )
            .not.toBe(parentSessionInitialTitle);
        const derivedParentTitle = queryIsolatedPostgres(
            `SELECT title FROM sessions WHERE id = '${parentSessionId}'::uuid`,
        );
        // The spawned child's task reuses the parent message, so both derivations can be the
        // same string (`XIHE-E2E-SPAWN …`); the title cannot tell the two rows apart. The
        // current-workspace list also renders rows without the standalone list's
        // `data-session-id` wrapper, so the unique `aria-current` row is the
        // identity check here (one resolved element, see the 896 reading).
        const parentSessionItem = page.locator('[data-testid="session-item"][aria-current="page"]');
        await expect(parentSessionItem).toBeVisible();
        await expect(parentSessionItem).toContainText(derivedParentTitle);
        await parentSessionItem.click({ button: "right" });
        await page.getByTestId("session-item-delete").click();
        const deleteWarning = page.getByTestId("session-delete-warning");
        await expect(deleteWarning).toBeVisible();
        await expect(page.getByTestId("modal-backdrop")).toHaveCSS("opacity", "1");
        await expect(deleteWarning).toContainText(
            /子会话和运行会保留|Spawned child sessions and runs remain/,
        );
        const confirmDelete = page.getByTestId("session-delete-confirm");
        await expect(confirmDelete).toBeVisible();
        const deleteButtonStyle = await confirmDelete.evaluate((element) => {
            const style = getComputedStyle(element);
            return {
                color: style.color,
                backgroundColor: style.backgroundColor,
                pointerEvents: style.pointerEvents,
            };
        });
        expect(deleteButtonStyle.pointerEvents).toBe("auto");
        expect(deleteButtonStyle.color).not.toBe(deleteButtonStyle.backgroundColor);
        const deleteWarningScreenshotPath = test.info().outputPath("parent-delete-warning.png");
        await page.screenshot({ scale: "css", path: deleteWarningScreenshotPath, fullPage: false });
        await test.info().attach("parent-delete-warning.png", {
            path: deleteWarningScreenshotPath,
            contentType: "image/png",
        });
        await confirmDelete.click();
        await expect(deleteWarning).toHaveCount(0);
        expect(
            scalarCount(`SELECT count(*) FROM sessions WHERE id = '${parentSessionId}'::uuid`),
        ).toBe(0);
        expect(
            scalarCount(
                `SELECT count(*) FROM inbox WHERE to_session_id = '${parentSessionId}'::uuid`,
            ),
        ).toBe(0);
        expect(
            scalarCount(`SELECT count(*) FROM sessions WHERE id = '${childSessionId}'::uuid`),
        ).toBe(1);
        expect(scalarCount(`SELECT count(*) FROM chat_runs WHERE id = '${childRunId}'::uuid`)).toBe(
            1,
        );

        // 父会话被删 ⇒ 子会话委派树"断根"，read-only
        // 预算视图按设计 fail-closed：CP `DelegationBudgetService.treeBroken()`
        // （DelegationBudgetService.java:425-429）返回 409 DELEGATION_POLICY_INVALID，UI
        // `SessionList.vue:106-119` 已 catch+warn（不抛错、不渲染预算 chip）。这是**预期失败**，
        // 因此这里显式断言它的形态，并在文末把它单独登记进噪声白名单；其余噪声仍要求为空。
        const childDelegationUsagePath = `/api/v1/sessions/${childSessionId}/delegation-usage`;
        const expectedDelegationUsage409 = page.waitForResponse(
            (response) =>
                response.request().method() === "GET" &&
                new URL(response.url()).pathname === childDelegationUsagePath,
            { timeout: LONG_TIMEOUT_MS },
        );
        await page.goto(workspaceSessionPath(workspaceId, childSessionId), { waitUntil: "load" });
        await expect(page).toHaveURL(workspaceSessionPath(workspaceId, childSessionId));
        await expect(page.getByTestId("chat-input")).toBeVisible();
        await expect(page.getByTestId("workspace-tree-loading")).toBeHidden({
            timeout: LONG_TIMEOUT_MS,
        });
        const delegationUsageResponse = await expectedDelegationUsage409;
        expect(delegationUsageResponse.status(), "the budget view fails closed").toBe(409);
        const delegationUsageProblem = (await delegationUsageResponse.json()) as {
            code?: string;
            detail?: string;
        };
        expect(delegationUsageProblem.code).toBe("DELEGATION_POLICY_INVALID");
        // wire 上的 detail 形态（spawn15 实测）：
        // 「Delegation ancestor is missing: spawn ancestor session <uuid>」。
        expect(delegationUsageProblem.detail ?? "").toMatch(/Delegation ancestor is missing/i);
        // UI 降级可见性：子会话行照常渲染（delegated 徽标在），但预算 chip 不得出现。
        await expect(page.getByTestId("session-delegated-badge").first()).toBeVisible({
            timeout: LONG_TIMEOUT_MS,
        });
        await expect(page.getByTestId("session-delegation-chip")).toHaveCount(0);
        const childAfterDeleteScreenshotPath = test
            .info()
            .outputPath("child-after-parent-delete.png");
        await page.screenshot({
            scale: "css",
            path: childAfterDeleteScreenshotPath,
            fullPage: false,
        });
        await test.info().attach("child-after-parent-delete.png", {
            path: childAfterDeleteScreenshotPath,
            contentType: "image/png",
        });

        await Promise.allSettled(httpFailureCaptures);
        expect(browserChatRequests).toContain("POST");
        /**
         * 契约（全文件唯一登记项，**不是豁免**）：父会话删除后，子会话的团队板与委派预算视图
         * 都按设计 fail-closed，回一条 409：
         * - `GET /api/v1/sessions/<本次 childSessionId>/team-tasks`
         *   ⇒ 409 `TEAM_TASK_TREE_BROKEN`，detail 以 `ancestor_missing: spawn ancestor session …` 开头
         *   （CP `TeamTaskService.boardOf()` 捕获 `DelegationChainWalker.AncestorMissingException`）；
         * - `GET /api/v1/sessions/<本次 childSessionId>/delegation-usage`
         *   ⇒ 409 `DELEGATION_POLICY_INVALID`，detail 为 `Delegation ancestor is missing: …`
         *   （CP `DelegationBudgetService.treeBroken()`）。
         * 这是**契约**（父删后子会话团队板 fail-closed），不是把缺陷洗成夹具噪声：白名单按
         * `method + 精确 pathname + status + problem.code + problem.detail` 五要素逐条匹配，
         * **禁止** `status === 409` 或 `code` 单条件放行；任何其它失败一律判红。
         * 失效条件：若将来产品改语义 (a)（父删后子会话团队板回退为自己当根 / 团队板仍可用），
         * 后端不再返回这两条 409 ⇒ **此过滤器必须删除**，并把断言改成「200 + 团队板可读」。
         */
        const childTeamTasksPath = `/api/v1/sessions/${childSessionId}/team-tasks`;
        const expectedParentDeleteFailClosed: Array<{
            method: string;
            pathname: string;
            status: number;
            code: string;
            detail: RegExp;
        }> = [
            {
                method: "GET",
                pathname: childTeamTasksPath,
                status: 409,
                code: "TEAM_TASK_TREE_BROKEN",
                detail: /ancestor_missing/i,
            },
            {
                method: "GET",
                pathname: childDelegationUsagePath,
                status: 409,
                code: "DELEGATION_POLICY_INVALID",
                detail: /ancestor_missing|ancestor is missing/i,
            },
        ];
        const isExpectedDelegationUsageAfterParentDelete = (failure: {
            method: string;
            url: string;
            status: number;
            problemCode: string | null;
            problemDetail: string | null;
        }): boolean => {
            const pathname = new URL(failure.url).pathname;
            return expectedParentDeleteFailClosed.some(
                (expected) =>
                    failure.method === expected.method &&
                    pathname === expected.pathname &&
                    failure.status === expected.status &&
                    failure.problemCode === expected.code &&
                    expected.detail.test(failure.problemDetail ?? ""),
            );
        };
        const expectedHttpFailures = browserHttpFailures.filter(
            isExpectedDelegationUsageAfterParentDelete,
        );
        expect(
            [
                ...new Set(expectedHttpFailures.map((failure) => new URL(failure.url).pathname)),
            ].sort(),
            "both fail-closed 409s must still be observed (else the whitelist is stale)",
        ).toEqual([childDelegationUsagePath, childTeamTasksPath].sort());
        const unexpectedHttpFailures = browserHttpFailures.filter(
            (failure) => !isExpectedDelegationUsageAfterParentDelete(failure),
        );
        expect(unexpectedHttpFailures, JSON.stringify(unexpectedHttpFailures, null, 2)).toEqual([]);
        const isExpectedConsoleError = (event: (typeof consoleErrorEvents)[number]): boolean =>
            expectedParentDeleteFailClosed.some((expected) =>
                event.sourceUrl.endsWith(expected.pathname),
            ) && /409/.test(event.text);
        const unexpectedConsoleErrors = consoleErrorEvents
            .filter((event) => !isExpectedConsoleError(event))
            .map((event) => event.text);
        expect(unexpectedConsoleErrors, JSON.stringify(unexpectedConsoleErrors, null, 2)).toEqual(
            [],
        );
        expect(apiFailures).toEqual([]);
        expect(derivedStateResponses.every((item) => item.status === 200)).toBe(true);
        // 放在最后：`<MessageScrollerContent>` 递归问题由 lane-mscroll 修，修好后本行即绿。
        expect(pageErrors).toEqual([]);

        await test.info().attach("agent-spawn-evidence.json", {
            body: Buffer.from(
                JSON.stringify(
                    {
                        parentSessionId,
                        parentRunId,
                        sessionRunsRequests: sessionRunsResponses.length,
                        childSessionId,
                        childRunId,
                        principalId,
                        browserChatRequests,
                        // 证据：删父后子会话预算视图的 fail-closed 409（预期，已显式登记）。
                        delegationUsageAfterParentDelete: {
                            path: childDelegationUsagePath,
                            status: delegationUsageResponse.status(),
                            code: delegationUsageProblem.code,
                            detail: delegationUsageProblem.detail,
                            requestId: expectedHttpFailures[0]?.requestId ?? null,
                            observedFailures: expectedHttpFailures.length,
                            whitelistedConsoleErrors:
                                consoleErrorEvents.filter(isExpectedConsoleError).length,
                        },
                    },
                    null,
                    2,
                ),
            ),
            contentType: "application/json",
        });
    } finally {
        await Promise.allSettled(httpFailureCaptures);
        const browserErrorsPath = test.info().outputPath("host-browser-errors.json");
        await writeFile(
            browserErrorsPath,
            JSON.stringify(
                { consoleErrorEvents, browserHttpFailures, pageErrors, apiFailures },
                null,
                2,
            ),
        );
        await test.info().attach("host-browser-errors.json", {
            path: browserErrorsPath,
            contentType: "application/json",
        });
        if (childReleaseNeeded) {
            const release = await request
                .post(`${FAKE_LLM_URL}/__test/release-spawn-child`)
                .catch((cause) => {
                    console.warn("Could not release fake spawn child during test cleanup", cause);
                    return null;
                });
            if (release && !release.ok()) {
                console.warn("Fake spawn child cleanup returned an error", release.status());
            }
        }
    }
}
