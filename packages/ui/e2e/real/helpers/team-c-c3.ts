/**
 * C3：durable answer 跨重启存活与 D-1836 洁净度判据。
 *
 * <p>由 `team-c-group.spec.ts` 拆分而来。
 */
import { expect, type APIRequestContext } from "@playwright/test";
import { CP_URL } from "./journey";
import { LONG_TIMEOUT_MS } from "../../timeouts";
import {
    BUDGET,
    type Status,
    type Check,
    scrub,
    writeRunFile,
    pollUntil,
    psql,
    psqlScalar,
} from "./team-c-env";
import { killCpDeclared, cpRestartEnv, restartCp } from "./team-c-cp";
import {
    buildFixture,
    newSession,
    openSse,
    submitChat,
    waitPendingQuestion,
    runStatus,
    scanD1836,
    scanCpLogs,
    HOST_CONTROL_URL,
    HOST_CONTROL_TOKEN,
    agentFault,
} from "./team-c-fixtures";

export async function runC3({ request }: { request: APIRequestContext }): Promise<void> {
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
    const fx = await buildFixture(request, "c3");
    const session = await newSession(request, fx, "task-12 C3 durable answer");
    const sse = await openSse(fx, session.sessionId);
    const admission = await submitChat(
        request,
        fx,
        session,
        `XIHE-E2E-CHAIN ask-user XIHE-E2E-ASK T12C C3 durable ${Date.now()}`,
    );
    if (admission.status !== 202 || !admission.runId) {
        sse.close();
        writeRunFile("C3", {
            status: "FAIL",
            checks: [
                {
                    criterion: "C3",
                    check: "chat admission",
                    expected: "HTTP 202",
                    observed: `HTTP ${admission.status}`,
                    status: "FAIL" as Status,
                    at: new Date().toISOString(),
                },
            ],
        });
        expect(
            admission.status,
            `ask_user run must be admitted (HTTP 202 + runId), got HTTP ${admission.status}: ${admission.text.slice(0, 200)}`,
        ).toBe(202);
        expect(admission.runId, "ask_user admission must return a runId").toBeTruthy();
    }
    const runId = admission.runId;
    const pending = await waitPendingQuestion(runId);
    if (!pending.ok) {
        sse.close();
        record(
            "pending question row",
            "at least one pending user_questions row",
            JSON.stringify(pending.value),
            "FAIL",
        );
        writeRunFile("C3", { status: "PRECONDITION_UNMET", checks });
        expect(
            pending.ok,
            `C3 run must have a pending user_questions row: ${JSON.stringify(pending.value)}`,
        ).toBe(true);
    }
    const questionId = pending.value[0]?.[0] ?? "";
    const answerText = `T12C C3 durable ${Date.now()}`;
    // force the CP→Agent respond call to fail. The runner-owned
    // transparent proxy answers only this path with 502; the Agent keeps
    // running and the C3 flow (answer durable → park → replay) is real.
    const controlExposed = Boolean(HOST_CONTROL_URL && HOST_CONTROL_TOKEN);
    const arm = await agentFault("arm");
    record(
        "respond failpoint armed",
        "HTTP 200 + armed=true on /internal/v1/agent/user-question/respond",
        JSON.stringify(arm),
        arm.ok ? "PASS" : controlExposed ? "FAIL" : "UNMEASURED",
    );
    let respondParked = false;
    const answer = await request.post(`${CP_URL}/api/v1/user-questions/${questionId}/answer`, {
        headers: fx.headers,
        data: { answer: answerText },
        timeout: LONG_TIMEOUT_MS,
    });
    record(
        "answer durable (respond may or may not have reached the Agent)",
        "HTTP 200 or the documented 502 delivery failure with the row still answered",
        `HTTP ${answer.status()} ${(await answer.text()).slice(0, 200)}`,
        [200, 502].includes(answer.status()) ? "PASS" : "FAIL",
    );
    const answeredRow =
        psql(
            `SELECT state, coalesce(answer,''), coalesce(settled_at::text,'') FROM user_questions WHERE id = '${questionId}'`,
        )[0] ?? [];
    record(
        "answer row is the durable fact",
        "state=answered and answer text stored",
        JSON.stringify(answeredRow),
        answeredRow[0] === "answered" && answeredRow[1] === answerText ? "PASS" : "FAIL",
    );
    if (arm.ok) {
        const parkLog = await pollUntil(
            () => scanCpLogs(/chat_run_respond_failed_park_for_replay/),
            (scan) => scan.hits > 0,
            BUDGET.wait,
        );
        const parkedStatus = psqlScalar(`SELECT status FROM chat_runs WHERE id = '${runId}'`);
        respondParked = parkLog.ok && parkedStatus === "queued";
        record(
            "forced respond failure parked the run",
            "log signature chat_run_respond_failed_park_for_replay + chat_runs.status=queued",
            `hits=${parkLog.value.hits} status=${parkedStatus} log=${JSON.stringify(parkLog.value.lines).slice(0, 400)}`,
            respondParked ? "PASS" : "FAIL",
        );
        const disarm = await agentFault("disarm");
        record(
            "respond failpoint disarmed before replay",
            "HTTP 200 + armed=false",
            JSON.stringify(disarm),
            disarm.ok ? "PASS" : "FAIL",
        );
    } else {
        record(
            "forced respond failure parked the run",
            "log signature chat_run_respond_failed_park_for_replay + chat_runs.status=queued",
            controlExposed
                ? "failpoint could not be armed; park path not exercised"
                : "UNMEASURED: runner did not expose XIHE_E2E_HOST_CONTROL_URL/TOKEN",
            controlExposed ? "FAIL" : "UNMEASURED",
        );
    }

    const killed = await killCpDeclared();
    const restarted = await restartCp(cpRestartEnv());
    record(
        "CP kill + restart",
        "new pid + health 200",
        JSON.stringify({ killed, restarted }),
        restarted.pid > 0 && restarted.pid !== killed.pid ? "PASS" : "FAIL",
    );

    const survived =
        psql(
            `SELECT state, coalesce(answer,''), coalesce(settled_at::text,'') FROM user_questions WHERE id = '${questionId}'`,
        )[0] ?? [];
    record(
        "answer durable across the restart",
        "state=answered and the same answer text after restart",
        JSON.stringify(survived),
        survived[0] === "answered" && survived[1] === answerText ? "PASS" : "FAIL",
    );

    const replay = await pollUntil(
        () => runStatus(runId),
        (status) =>
            /^(succeeded|failed|partial|cancelled|ambiguous|running|streaming|waiting)\|/.test(
                status,
            ),
        BUDGET.wait,
    );
    record(
        "run resumes / drains after the answer (evidence)",
        "run leaves the crash window (any live/terminal state)",
        replay.value,
        replay.ok ? "PASS" : "FAIL",
    );
    if (respondParked) {
        const replayState = replay.value.split("|", 1)[0];
        record(
            "parked run left queued after the drain",
            "chat_run is no longer queued once the answer is replayed",
            `state=${replayState} raw=${replay.value}`,
            replay.ok && replayState !== "queued" ? "PASS" : "FAIL",
        );
    }

    const d1836 = scanD1836();
    record(
        "D-1836 signature absent from CP logs",
        "zero 'No active transaction' hits",
        `hits=${d1836.hits} ${JSON.stringify(d1836.lines).slice(0, 400)}`,
        d1836.hits === 0 ? "PASS" : "FAIL",
    );
    record(
        "forced respond failure → park → replay",
        "answer persists, run parks and replays after the fault is removed",
        controlExposed
            ? `respondParked=${respondParked} replay=${replay.value}`
            : "UNMEASURED: runner did not expose XIHE_E2E_HOST_CONTROL_URL/TOKEN",
        controlExposed
            ? respondParked && replay.ok && replay.value.split("|", 1)[0] !== "queued"
                ? "PASS"
                : "FAIL"
            : "UNMEASURED",
    );

    sse.close();
    const failed = checks.filter((check) => check.status === "FAIL").length;
    writeRunFile("C3", { status: failed ? "FAIL" : "PASS", runId, checks });
    expect(
        checks.filter((check) => check.status === "FAIL"),
        JSON.stringify(checks, null, 2),
    ).toHaveLength(0);
}
