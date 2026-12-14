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
import { expect, test } from "@playwright/test";
import { CP_URL } from "./helpers/journey";
import { LONG_TIMEOUT_MS } from "../timeouts";
import type { Status, Check } from "./helpers/team-c-env";
import {
    ENABLED,
    RUN_ID,
    PROFILE,
    PG_CONTAINER,
    PG_DATABASE,
    RUN_LEASE_CREDENTIAL_AVAILABLE,
    SPAWN_AGENT_LANE,
    BUDGET,
    scrub,
    writeRunFile,
    pollUntil,
    psql,
    psqlScalar,
    readWaitingMouth,
} from "./helpers/team-c-env";
import { killCpDeclared, cpRestartEnv, restartCp } from "./helpers/team-c-cp";
import {
    buildFixture,
    buildSpawnFixture,
    newSession,
    openSse,
    submitChat,
    waitPendingQuestion,
    runStatus,
    scanD1836,
    scanCpLogs,
} from "./helpers/team-c-fixtures";
import { runC3 } from "./helpers/team-c-c3";
import { runC4 } from "./helpers/team-c-c4";

test.describe("task-12 C group — real-stack kill/restart criteria @host", () => {
    test.skip(!ENABLED, "set XIHE_E2E_TEAM_C=1 and boot an owned e2e-host stack (see file header)");
    test.skip(!RUN_ID, "requires the isolated host stack (XIHE_E2E_RUN_ID)");
    test.skip(PROFILE !== "host", "C group is a @host lane");
    test.skip(
        !RUN_LEASE_CREDENTIAL_AVAILABLE,
        "CP /internal/v1/chat/runs/** needs a per-run lease (RunLeaseEndpointPolicy.java:29-30); the harness cannot mint one yet",
    );
    test.skip(!PG_CONTAINER || !PG_DATABASE, "requires XIHE_E2E_PG_CONTAINER/DATABASE");

    test("C1 ask_user waiting run lands checkpoints without latching", async ({ request }) => {
        const checks: Check[] = [];
        const record = (check: string, expected: string, observed: string, status: Status) =>
            checks.push({
                criterion: "C1",
                check,
                expected,
                observed: scrub(observed),
                status,
                at: new Date().toISOString(),
            });
        const fx = await buildFixture(request, "c1");
        const session = await newSession(request, fx, "task-12 C1 ask_user");
        const sse = await openSse(fx, session.sessionId);
        const question = `T12C C1 验收问题 ${Date.now()} 请确认继续`;
        const admission = await submitChat(
            request,
            fx,
            session,
            `XIHE-E2E-CHAIN ask-user XIHE-E2E-ASK ${question}`,
        );
        record(
            "chat admission",
            "HTTP 202 + runId",
            `HTTP ${admission.status} ${admission.text.slice(0, 200)}`,
            admission.status === 202 && admission.runId ? "PASS" : "PRECONDITION_UNMET",
        );
        if (admission.status !== 202 || !admission.runId) {
            sse.close();
            writeRunFile("C1", { status: "FAIL", checks });
            expect(
                admission.status,
                `ask_user run must be admitted (HTTP 202 + runId), got HTTP ${admission.status}: ${admission.text.slice(0, 200)}`,
            ).toBe(202);
            expect(admission.runId, "ask_user admission must return a runId").toBeTruthy();
        }
        const runId = admission.runId;

        const pending = await waitPendingQuestion(runId);
        record(
            "user_questions pending row",
            ">=1 row state=pending (run is in the ask_user wait)",
            JSON.stringify(pending.value),
            pending.ok ? "PASS" : "FAIL",
        );
        const questionId = pending.value[0]?.[0] ?? "";

        const checkpoints = Number(
            psqlScalar(
                `SELECT count(*) FROM agent_graph_checkpoints c JOIN agent_graph_checkpoint_lineages l ` +
                    `ON l.lineage_id = c.lineage_id WHERE l.source_run_id = '${runId}'`,
            ),
        );
        const writes = Number(
            psqlScalar(
                `SELECT count(*) FROM agent_graph_checkpoint_writes w JOIN agent_graph_checkpoint_lineages l ` +
                    `ON l.lineage_id = w.lineage_id WHERE l.source_run_id = '${runId}'`,
            ),
        );
        record(
            "checkpoint landed",
            "checkpoints>=1 and writes>=1",
            `checkpoints=${checkpoints} writes=${writes}`,
            checkpoints >= 1 && writes >= 1 ? "PASS" : "FAIL",
        );
        const payloadAskUser = Number(
            psqlScalar(
                `SELECT count(*) FROM agent_graph_checkpoints c JOIN agent_graph_checkpoint_lineages l ` +
                    `ON l.lineage_id = c.lineage_id WHERE l.source_run_id = '${runId}' ` +
                    // the payload column is `checkpoint_blob BYTEA`; `encode(...,'escape')` is a
                    // text-safe projection that cannot throw on binary (unlike convert_from).
                    `AND encode(checkpoint_blob,'escape') LIKE '%ask_user%'`,
            ),
        );
        record(
            "pending AI tool call inside the checkpoint",
            ">=1 decoded checkpoint payload contains ask_user",
            `hits=${payloadAskUser}/${checkpoints}`,
            payloadAskUser >= 1 ? "PASS" : "FAIL",
        );
        const status = runStatus(runId);
        record(
            "not latched",
            "run status is a live wait (not failed/cancelled/ambiguous)",
            status,
            /^(queued|accepted|running|streaming|waiting|awaiting_approval)\|/.test(status)
                ? "PASS"
                : "FAIL",
        );

        const mouth = await readWaitingMouth(request, "user-questions", runId);
        const item = mouth.body.items?.[0];
        const topKeys = Object.keys(mouth.body).sort().join(",");
        const itemKeys = item ? Object.keys(item).sort().join(",") : "";
        record(
            "internal waiting mouth envelope",
            "HTTP 200, top keys runId+items, one item state=pending, minimised keys",
            `HTTP ${mouth.status} top=${topKeys} item=${itemKeys} body=${mouth.text.slice(0, 240)}`,
            mouth.status === 200 &&
                topKeys === "items,runId" &&
                item?.state === "pending" &&
                itemKeys
                    .split(",")
                    .every((key) => ["expiresAt", "questionId", "state"].includes(key))
                ? "PASS"
                : "FAIL",
        );

        // C1 negative control: the same-stack fixture chain
        // `unregistered_schema` emits one tool call whose name is not in the
        // graph registry. The Agent's chat model adapter (`_check_response`,
        // api_chat_model.py) rejects it before the graph dispatches, so the run
        // MUST fail closed with TOOL_NOT_AUTHORIZED and no checkpoint may be
        // persisted. Turning the chain off (ordinary success) produces a
        // succeeded run instead, so the first check below goes FAIL — this
        // cannot silently pass.
        const negativeSession = await newSession(request, fx, "task-12 C1 unregistered schema");
        const negativeSse = await openSse(fx, negativeSession.sessionId);
        const negativeAdmission = await submitChat(
            request,
            fx,
            negativeSession,
            "XIHE-E2E-CHAIN unregistered_schema C1 negative control",
        );
        record(
            "negative control chat admission",
            "HTTP 202 + runId",
            `HTTP ${negativeAdmission.status} ${negativeAdmission.text.slice(0, 200)}`,
            negativeAdmission.status === 202 && negativeAdmission.runId ? "PASS" : "FAIL",
        );
        if (negativeAdmission.status === 202 && negativeAdmission.runId) {
            const negativeRunId = negativeAdmission.runId;
            const terminal = await pollUntil(
                () => runStatus(negativeRunId),
                (runStatusText) =>
                    /^(succeeded|failed|partial|cancelled|ambiguous)\|/.test(runStatusText),
                BUDGET.wait,
            );
            const [negativeStatus, negativeCode] = terminal.value.split("|", 2);
            const failedClosed =
                terminal.ok &&
                negativeStatus === "failed" &&
                negativeCode === "TOOL_NOT_AUTHORIZED";
            record(
                "negative control: unregistered tool call fails closed",
                "run status=failed with errorCode=TOOL_NOT_AUTHORIZED",
                `status=${terminal.value} waited=${terminal.waitedMs}ms`,
                failedClosed ? "PASS" : "FAIL",
            );
            const persistedCheckpoints = Number(
                psqlScalar(
                    `SELECT count(*) FROM agent_graph_checkpoints c ` +
                        `JOIN agent_graph_checkpoint_lineages l ON l.lineage_id = c.lineage_id ` +
                        `WHERE l.source_run_id = '${negativeRunId}' ` +
                        `AND encode(c.checkpoint_blob,'escape') LIKE '%xihe_e2e_unregistered_schema_probe%'`,
                ),
            );
            const persistedWrites = Number(
                psqlScalar(
                    `SELECT count(*) FROM agent_graph_checkpoint_writes w ` +
                        `JOIN agent_graph_checkpoint_lineages l ON l.lineage_id = w.lineage_id ` +
                        `WHERE l.source_run_id = '${negativeRunId}' ` +
                        `AND encode(w.value_blob,'escape') LIKE '%xihe_e2e_unregistered_schema_probe%'`,
                ),
            );
            record(
                "negative control: checkpoint saver latched (no unknown schema persisted)",
                "0 checkpoint payloads / 0 pending writes contain the unregistered tool call",
                `checkpoints=${persistedCheckpoints} writes=${persistedWrites} runStatus=${runStatus(negativeRunId)}`,
                failedClosed && persistedCheckpoints === 0 && persistedWrites === 0
                    ? "PASS"
                    : "FAIL",
            );
        } else {
            record(
                "negative control: unregistered tool call fails closed",
                "run status=failed with errorCode=TOOL_NOT_AUTHORIZED",
                "run was not admitted, so the latch cannot be proven",
                "FAIL",
            );
        }
        negativeSse.close();

        sse.close();
        const failed = checks.filter((check) => check.status === "FAIL").length;
        writeRunFile("C1", {
            status: failed ? "FAIL" : "PASS",
            runId,
            sessionId: session.sessionId,
            questionId,
            checks,
        });
        expect(
            checks.filter((check) => check.status === "FAIL"),
            JSON.stringify(checks, null, 2),
        ).toHaveLength(0);
    });

    test("C2 kill CP → restart → answered direct-return, pending re-arms without re-asking", async ({
        request,
    }) => {
        const checks: Check[] = [];
        const record = (check: string, expected: string, observed: string, status: Status) =>
            checks.push({
                criterion: "C2",
                check,
                expected,
                observed: scrub(observed),
                status,
                at: new Date().toISOString(),
            });

        const fx = await buildFixture(request, "c2");
        const pendingSession = await newSession(request, fx, "task-12 C2 pending");
        const answeredSession = await newSession(request, fx, "task-12 C2 answered");
        const ssePending = await openSse(fx, pendingSession.sessionId);
        const sseAnswered = await openSse(fx, answeredSession.sessionId);

        const pendingAdmission = await submitChat(
            request,
            fx,
            pendingSession,
            `XIHE-E2E-CHAIN ask-user XIHE-E2E-ASK T12C C2 pending ${Date.now()}`,
        );
        const answeredAdmission = await submitChat(
            request,
            fx,
            answeredSession,
            `XIHE-E2E-CHAIN ask-user XIHE-E2E-ASK T12C C2 answered ${Date.now()}`,
        );
        record(
            "two runs admitted",
            "both HTTP 202",
            `pending=${pendingAdmission.status} answered=${answeredAdmission.status}`,
            pendingAdmission.status === 202 && answeredAdmission.status === 202 ? "PASS" : "FAIL",
        );
        if (pendingAdmission.status !== 202 || answeredAdmission.status !== 202) {
            ssePending.close();
            sseAnswered.close();
            writeRunFile("C2", { status: "FAIL", checks });
            expect(
                pendingAdmission.status,
                `pending ask_user run must be admitted, got HTTP ${pendingAdmission.status}: ${pendingAdmission.text.slice(0, 200)}`,
            ).toBe(202);
            expect(
                answeredAdmission.status,
                `answered ask_user run must be admitted, got HTTP ${answeredAdmission.status}: ${answeredAdmission.text.slice(0, 200)}`,
            ).toBe(202);
            expect(
                pendingAdmission.runId && answeredAdmission.runId,
                "both ask_user admissions must return a runId",
            ).toBeTruthy();
        }

        const pendingRun = pendingAdmission.runId;
        const answeredRun = answeredAdmission.runId;
        const pendingRow = await waitPendingQuestion(pendingRun);
        const answeredRow = await waitPendingQuestion(answeredRun);
        record(
            "pending/answered preconditions",
            "both runs have a pending question before the kill",
            `pending=${JSON.stringify(pendingRow.value)} answered=${JSON.stringify(answeredRow.value)}`,
            pendingRow.ok && answeredRow.ok ? "PASS" : "FAIL",
        );
        if (!pendingRow.ok || !answeredRow.ok) {
            ssePending.close();
            sseAnswered.close();
            writeRunFile("C2", { status: "FAIL", checks });
            expect(
                pendingRow.ok && answeredRow.ok,
                `both runs must have a pending question before the kill: pending=${JSON.stringify(pendingRow.value)} answered=${JSON.stringify(answeredRow.value)}`,
            ).toBe(true);
        }
        const pendingQuestionId = pendingRow.value[0]?.[0] ?? "";
        const answeredQuestionId = answeredRow.value[0]?.[0] ?? "";
        const pendingExpiry = pendingRow.value[0]?.[3] ?? "";

        const answerText = `T12C C2 answered ${Date.now()}`;
        const answerResponse = await request.post(
            `${CP_URL}/api/v1/user-questions/${answeredQuestionId}/answer`,
            { headers: fx.headers, data: { answer: answerText }, timeout: LONG_TIMEOUT_MS },
        );
        record(
            "answer durable before the kill",
            "HTTP 200 and the row is settled as answered",
            `HTTP ${answerResponse.status()} ${(await answerResponse.text()).slice(0, 200)}`,
            answerResponse.status() === 200 ? "PASS" : "FAIL",
        );

        const beforePending = await readWaitingMouth(request, "user-questions", pendingRun);
        const beforeAnswered = await readWaitingMouth(request, "user-questions", answeredRun);

        const killed = await killCpDeclared();
        record(
            "CP killed with declaration",
            "CP stops answering /actuator/health",
            JSON.stringify(killed),
            "PASS",
        );
        const cpEnv = cpRestartEnv();
        const restarted = await restartCp(cpEnv);
        record(
            "CP restarted and ready",
            "pid changed, /actuator/health=200",
            `oldPid=${killed.pid} newPid=${restarted.pid} readyMs=${restarted.readyMs} jar=${cpEnv.jar}`,
            restarted.pid > 0 && restarted.pid !== killed.pid ? "PASS" : "FAIL",
        );

        const afterPending = await readWaitingMouth(request, "user-questions", pendingRun);
        const afterAnswered = await readWaitingMouth(request, "user-questions", answeredRun);
        const pendingItem = afterPending.body.items?.[0];
        const answeredItem = afterAnswered.body.items?.[0];
        record(
            "pending re-arms after restart (same question, same expiry)",
            "state=pending, same questionId, expiresAt unchanged",
            `before=${JSON.stringify(beforePending.body)} after=${JSON.stringify(afterPending.body)}`,
            afterPending.status === 200 &&
                pendingItem?.state === "pending" &&
                pendingItem.questionId === pendingQuestionId &&
                (pendingItem.expiresAt ?? "") === pendingExpiry
                ? "PASS"
                : "FAIL",
        );
        const pendingCount = Number(
            psqlScalar(`SELECT count(*) FROM user_questions WHERE run_id = '${pendingRun}'`),
        );
        record(
            "pending question not re-asked (no second row)",
            "exactly 1 user_questions row for the pending run",
            `rows=${pendingCount} before=${JSON.stringify(beforePending.body.items)}`,
            pendingCount === 1 ? "PASS" : "FAIL",
        );
        record(
            "answered direct-return after restart (no human round-trip)",
            "state=answered with the stored answer",
            `status=${afterAnswered.status} before=${JSON.stringify(beforeAnswered.body)} ` +
                `after=${JSON.stringify(afterAnswered.body)}`,
            afterAnswered.status === 200 &&
                answeredItem?.state === "answered" &&
                answeredItem.answer === answerText &&
                answeredItem.questionId === answeredQuestionId
                ? "PASS"
                : "FAIL",
        );

        record(
            "observed run statuses after restart (evidence, not a gate)",
            "recorded for C3",
            `pendingRun=${runStatus(pendingRun)} answeredRun=${runStatus(answeredRun)}`,
            "PASS",
        );

        ssePending.close();
        sseAnswered.close();
        const failed = checks.filter((check) => check.status === "FAIL").length;
        writeRunFile("C2", {
            status: failed ? "FAIL" : "PASS",
            pendingRun,
            answeredRun,
            checks,
        });
        expect(
            checks.filter((check) => check.status === "FAIL"),
            JSON.stringify(checks, null, 2),
        ).toHaveLength(0);
    });

    test("C3 durable answer survives the restart and D-1836 stays clean", async ({ request }) => {
        await runC3({ request });
    });
    test("C3 negative control — failpoint off ⇒ respond succeeds, no park signature", async ({
        request,
    }) => {
        const checks: Check[] = [];
        const record = (check: string, expected: string, observed: string, status: Status) =>
            checks.push({
                criterion: "C3",
                check,
                expected,
                observed: scrub(observed),
                status,
                at: new Date().toISOString(),
            });
        const fx = await buildFixture(request, "c3neg");
        const session = await newSession(request, fx, "task-12 C3 negative control");
        const sse = await openSse(fx, session.sessionId);
        const admission = await submitChat(
            request,
            fx,
            session,
            `XIHE-E2E-CHAIN ask-user XIHE-E2E-ASK T12C C3 negative ${Date.now()}`,
        );
        record(
            "negative control chat admission",
            "HTTP 202 + runId",
            `HTTP ${admission.status} ${admission.text.slice(0, 200)}`,
            admission.status === 202 && admission.runId ? "PASS" : "PRECONDITION_UNMET",
        );
        if (admission.status !== 202 || !admission.runId) {
            sse.close();
            writeRunFile("C3-negative-control", { status: "FAIL", checks });
            expect(
                admission.status,
                `ask_user run must be admitted (HTTP 202 + runId), got HTTP ${admission.status}: ${admission.text.slice(0, 200)}`,
            ).toBe(202);
            expect(admission.runId, "ask_user admission must return a runId").toBeTruthy();
        }
        const runId = admission.runId;
        const pending = await waitPendingQuestion(runId);
        record(
            "pending question before the answer",
            ">=1 pending row",
            JSON.stringify(pending.value),
            pending.ok ? "PASS" : "PRECONDITION_UNMET",
        );
        if (!pending.ok) {
            sse.close();
            writeRunFile("C3-negative-control", { status: "FAIL", runId, checks });
            expect(
                pending.ok,
                `negative control run must have a pending question row: ${JSON.stringify(pending.value)}`,
            ).toBe(true);
        }
        const questionId = pending.value[0]?.[0] ?? "";
        const answerText = `T12C C3 negative ${Date.now()}`;

        // Deliberately DO NOT arm /agent-fault: the same answer round-trip must
        // succeed without the park signature. This is the falsification half of
        // the C3 failpoint: proving park is caused by the injected 502, not by
        // the topology.
        const answer = await request.post(`${CP_URL}/api/v1/user-questions/${questionId}/answer`, {
            headers: fx.headers,
            data: { answer: answerText },
            timeout: LONG_TIMEOUT_MS,
        });
        record(
            "answer delivered without the failpoint",
            "HTTP 200",
            `HTTP ${answer.status()} ${(await answer.text()).slice(0, 200)}`,
            answer.status() === 200 ? "PASS" : "FAIL",
        );
        const answeredRow =
            psql(
                `SELECT state, coalesce(answer,'') FROM user_questions WHERE id = '${questionId}'`,
            )[0] ?? [];
        record(
            "answer durable",
            "state=answered with the stored answer",
            JSON.stringify(answeredRow),
            answeredRow[0] === "answered" && answeredRow[1] === answerText ? "PASS" : "FAIL",
        );

        const parkScan = scanCpLogs(
            new RegExp(`chat_run_respond_failed_park_for_replay[^\\n]*runId=${runId}`),
        );
        record(
            "failpoint off ⇒ no park signature",
            "0 chat_run_respond_failed_park_for_replay lines for this runId",
            `hits=${parkScan.hits} ${JSON.stringify(parkScan.lines).slice(0, 300)}`,
            parkScan.hits === 0 ? "PASS" : "FAIL",
        );
        const status = runStatus(runId);
        record(
            "failpoint off ⇒ run not parked as queued",
            "chat_runs.status is not queued",
            status,
            status.split("|", 1)[0] !== "queued" ? "PASS" : "FAIL",
        );

        sse.close();
        const failed = checks.filter((check) => check.status === "FAIL").length;
        writeRunFile("C3-negative-control", { status: failed ? "FAIL" : "PASS", runId, checks });
        expect(
            checks.filter((check) => check.status === "FAIL"),
            JSON.stringify(checks, null, 2),
        ).toHaveLength(0);
    });

    test("C4 approval symmetric mouth reads facts without consuming", async ({ request }) => {
        await runC4({ request });
    });
    test("B5 steer attribution survives admission; parked steer recovers after restart", async ({
        request,
    }) => {
        test.skip(
            !SPAWN_AGENT_LANE,
            "B5 needs the spawn_agent fake-LLM lane to produce a real child Session",
        );
        const checks: Check[] = [];
        const record = (check: string, expected: string, observed: string, status: Status) =>
            checks.push({
                criterion: "B5",
                check,
                expected,
                observed: scrub(observed),
                status,
                at: new Date().toISOString(),
            });

        const fx = await buildSpawnFixture(request);
        const parent = await newSession(request, fx, "task-12 B5 parent");
        const sse = await openSse(fx, parent.sessionId);
        const token = `t12c-b5-${Date.now()}`;
        const admission = await submitChat(request, fx, parent, `XIHE-E2E-SPAWN ${token}`);
        if (admission.status !== 202 || !admission.runId) {
            sse.close();
            writeRunFile("B5", { status: "FAIL", checks });
            expect(
                admission.status,
                `spawn run must be admitted (HTTP 202 + runId), got HTTP ${admission.status}: ${admission.text.slice(0, 200)}`,
            ).toBe(202);
            expect(admission.runId, "spawn admission must return a runId").toBeTruthy();
        }
        const parentRun = admission.runId;
        // spawn_agent is approval-gated (audit action=approval_required in the B5 lane log);
        // without a decision the run just waits until the test budget expires.
        const spawnApproval = await pollUntil(
            () =>
                psql(
                    `SELECT request_id, state FROM approval_requests WHERE run_id = '${parentRun}' ORDER BY created_at`,
                ),
            (rows) => rows.length >= 1 && rows[0][1] === "pending",
            BUDGET.short,
        );
        if (spawnApproval.ok) {
            const decision = await request.post(
                `${CP_URL}/api/v1/chat/approvals/${spawnApproval.value[0][0]}/decision`,
                { headers: fx.headers, data: { decision: "once" }, timeout: LONG_TIMEOUT_MS },
            );
            record(
                "spawn_agent approval decided",
                "HTTP 200 (SPAWN_AGENT is approval-gated)",
                `HTTP ${decision.status()} ${(await decision.text()).slice(0, 200)}`,
                decision.status() === 200 ? "PASS" : "FAIL",
            );
        } else {
            record(
                "spawn_agent approval decided",
                "a pending approval row for the spawn run",
                JSON.stringify(spawnApproval.value),
                "PRECONDITION_UNMET",
            );
        }
        const child = await pollUntil(
            () =>
                psql(
                    `SELECT id, coalesce(spawned_from_session_id::text,''), coalesce(spawned_from_run_id::text,'') ` +
                        `FROM sessions WHERE spawned_from_session_id = '${parent.sessionId}' ORDER BY created_at DESC`,
                ),
            (rows) => rows.length >= 1,
            BUDGET.wait,
        );
        record(
            "real child Session spawned by the agent",
            "one sessions row with spawned_from_session_id = parent",
            JSON.stringify(child.value),
            child.ok ? "PASS" : "PRECONDITION_UNMET",
        );
        if (!child.ok) {
            sse.close();
            writeRunFile("B5", { status: "FAIL", parentRun, checks });
            expect(
                child.ok,
                `agent must spawn a real child Session: ${JSON.stringify(child.value)}`,
            ).toBe(true);
        }
        const childSessionId = child.value[0][0];

        const steerIdempotencyKey = `t12c-steer-${Date.now()}`;
        const steerText = `T12C B5 steer ${Date.now()}`;
        const steer = await request.post(`${CP_URL}/api/v1/sessions/${childSessionId}/steers`, {
            headers: { ...fx.headers, "Idempotency-Key": steerIdempotencyKey },
            data: { text: steerText },
            timeout: LONG_TIMEOUT_MS,
        });
        record(
            "steer enqueued",
            "HTTP 202",
            `HTTP ${steer.status()} ${(await steer.text()).slice(0, 240)}`,
            steer.status() === 202 ? "PASS" : "FAIL",
        );
        const attribution = await pollUntil(
            () =>
                psql(
                    `SELECT coalesce(source_kind,'<null>'), coalesce(from_session_id::text,'<null>'), ` +
                        `coalesce(content,'<null>'), status, coalesce(pause_reason,'') FROM session_follow_up_items ` +
                        `WHERE session_id = '${childSessionId}' AND idempotency_key = '${steerIdempotencyKey}'`,
                ),
            (rows) => rows.length >= 1,
            BUDGET.short,
        );
        const attributed = attribution.value[0] ?? [];
        record(
            "attribution stamped on the queue item",
            "source_kind=agent_steer and from_session_id=parent Session",
            JSON.stringify(attributed),
            attributed[0] === "agent_steer" && attributed[1] === parent.sessionId ? "PASS" : "FAIL",
        );

        const killed = await killCpDeclared();
        const restarted = await restartCp(cpRestartEnv());
        record(
            "CP kill + restart during the parked steer",
            "new pid + health 200",
            JSON.stringify({ killed, restarted }),
            restarted.pid > 0 && restarted.pid !== killed.pid ? "PASS" : "FAIL",
        );

        const recovered = await pollUntil(
            () =>
                psql(
                    `SELECT coalesce(source_kind,'<null>'), coalesce(from_session_id::text,'<null>'), ` +
                        `coalesce(content,'<null>'), status, coalesce(pause_reason,'') FROM session_follow_up_items ` +
                        `WHERE session_id = '${childSessionId}' AND idempotency_key = '${steerIdempotencyKey}'`,
                ),
            (rows) => rows.length >= 1 && !["queued", "paused"].includes(rows[0][3]),
            BUDGET.wait,
        );
        const after = recovered.value[0] ?? [];
        record(
            "attribution survives the admission content clear",
            "content cleared or replaced, source_kind/from_session_id still present",
            `before=${JSON.stringify(attributed)} after=${JSON.stringify(after)}`,
            after[0] === "agent_steer" && after[1] === parent.sessionId ? "PASS" : "FAIL",
        );
        record(
            "queue item leaves the pre-restart state (recovery observed)",
            "status is no longer the pre-kill `queued`",
            `status=${after[3] ?? "<missing>"} pause_reason=${after[4] ?? ""} waitedMs=${recovered.waitedMs}`,
            after[3] && after[3] !== "queued" ? "PASS" : "FAIL",
        );
        record(
            "steer continues into the child run after restart (D-1832 续跑)",
            "queue item reaches admitted/dispatched/completed",
            `status=${after[3] ?? "<missing>"} pause_reason=${after[4] ?? ""}`,
            recovered.ok ? "PASS" : "UNMEASURED",
        );
        record(
            "D-1836 observed in the same window",
            "zero 'No active transaction' hits",
            JSON.stringify(scanD1836()).slice(0, 400),
            scanD1836().hits === 0 ? "PASS" : "FAIL",
        );

        sse.close();
        const failed = checks.filter((check) => check.status === "FAIL").length;
        writeRunFile("B5", { status: failed ? "FAIL" : "PASS", parentRun, childSessionId, checks });
        expect(
            checks.filter((check) => check.status === "FAIL"),
            JSON.stringify(checks, null, 2),
        ).toHaveLength(0);
    });
});
