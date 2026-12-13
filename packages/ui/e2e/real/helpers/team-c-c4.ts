/**
 * C4：审批对称 mouth 只读事实、不消费。
 *
 * <p>由 `team-c-group.spec.ts` 拆分而来。
 */
import { expect, test, type APIRequestContext } from "@playwright/test";
import { CP_URL } from "./journey";
import { LONG_TIMEOUT_MS } from "../../timeouts";
import {
    WRITE_FILE_LANE,
    BUDGET,
    type Status,
    type Check,
    scrub,
    writeRunFile,
    pollUntil,
    psql,
    psqlScalar,
    readWaitingMouth,
} from "./team-c-env";
import { buildFixture, newSession, openSse, submitChat } from "./team-c-fixtures";

export async function runC4({ request }: { request: APIRequestContext }): Promise<void> {
    test.skip(
        !WRITE_FILE_LANE,
        "C4 needs the write_file fake-LLM lane to reach the approval face deterministically",
    );
    const checks: Check[] = [];
    const record = (check: string, expected: string, observed: string, status: Status) =>
        checks.push({
            criterion: "C4",
            check,
            expected,
            observed: scrub(observed),
            status,
            at: new Date().toISOString(),
        });
    // write_file must be *authorized* (write atom) but still require a human decision: the
    // approval gate is what writes approval_requests; without the atom CP answers
    // `authorization_grant_denied` before the approval face (2026-11-22 write_file lane log).
    const fx = await buildFixture(request, "c4", ["read", "write"]);
    const session = await newSession(request, fx, "task-12 C4 approval");
    const sse = await openSse(fx, session.sessionId);
    const path0 = `team-c-c4-${Date.now()}.md`;
    // The write_file lane emits one deterministic write_file call (its approval face is the run's
    // gate). The wf1-coding chain would need two user turns and is not needed here.
    const admission = await submitChat(
        request,
        fx,
        session,
        `XIHE-E2E-WRITE ${path0} task-12 C4 approval probe`,
    );
    if (admission.status !== 202 || !admission.runId) {
        sse.close();
        writeRunFile("C4", { status: "FAIL", checks });
        expect(
            admission.status,
            `write_file run must be admitted (HTTP 202 + runId), got HTTP ${admission.status}: ${admission.text.slice(0, 200)}`,
        ).toBe(202);
        expect(admission.runId, "write_file admission must return a runId").toBeTruthy();
    }
    const runId = admission.runId;
    const pending = await pollUntil(
        () =>
            psql(
                `SELECT request_id, state, coalesce(expires_at::text,''), coalesce(decided_at::text,''), ` +
                    `coalesce(grant_consumed_at::text,''), coalesce(dispatch_error_code,''), coalesce(decision_kind,'') ` +
                    `FROM approval_requests WHERE run_id = '${runId}' ORDER BY created_at`,
            ),
        (rows) => rows.length >= 1,
        BUDGET.wait,
    );
    record(
        "approval row exists",
        "at least one approval_requests row for the run",
        JSON.stringify(pending.value),
        pending.ok ? "PASS" : "PRECONDITION_UNMET",
    );
    if (!pending.ok) {
        sse.close();
        writeRunFile("C4", { status: "FAIL", checks });
        expect(
            pending.ok,
            `the run must reach the approval face (approval_requests row): ${JSON.stringify(pending.value)}`,
        ).toBe(true);
    }
    const requestId = pending.value[0][0];
    const immutableQuery = (id: string) =>
        psql(
            `SELECT state, coalesce(approved::text,''), coalesce(decided_at::text,''), ` +
                `coalesce(grant_consumed_at::text,''), coalesce(dispatch_error_code,''), coalesce(decision_kind,'') ` +
                `FROM approval_requests WHERE request_id = '${id}'`,
        )[0] ?? [];

    const before = immutableQuery(requestId);
    const firstRead = await readWaitingMouth(request, "approval", runId);
    const secondRead = await readWaitingMouth(request, "approval", runId);
    const afterRead = immutableQuery(requestId);
    record(
        "read is non-consuming",
        "two reads leave state/approved/decided_at/grant_consumed_at/dispatch_error_code/decision_kind unchanged",
        `before=${JSON.stringify(before)} after=${JSON.stringify(afterRead)}`,
        JSON.stringify(before) === JSON.stringify(afterRead) ? "PASS" : "FAIL",
    );
    record(
        "pending envelope is minimised",
        "HTTP 200, keys runId+items, item keys requestId/state(+expiresAt), no prompt/feedback/details/arguments",
        `first=${JSON.stringify(firstRead.body)} second=${JSON.stringify(secondRead.body)}`,
        firstRead.status === 200 &&
            Object.keys(firstRead.body).sort().join(",") === "items,runId" &&
            firstRead.body.items?.[0]?.state === "pending" &&
            !/"prompt"|"feedback"|"details"|"arguments"/.test(firstRead.text)
            ? "PASS"
            : "FAIL",
    );

    const decision = await request.post(`${CP_URL}/api/v1/chat/approvals/${requestId}/decision`, {
        headers: fx.headers,
        data: { decision: "once" },
        timeout: LONG_TIMEOUT_MS,
    });
    record(
        "decision applied",
        "HTTP 200",
        `HTTP ${decision.status()} ${(await decision.text()).slice(0, 200)}`,
        decision.status() === 200 ? "PASS" : "FAIL",
    );
    const approvedBefore = immutableQuery(requestId);
    const approvedRead = await readWaitingMouth(request, "approval", runId);
    const approvedAfter = immutableQuery(requestId);
    record(
        "approved row read is non-consuming",
        "state=approved returned; row columns unchanged; no expiresAt on a decided row",
        `before=${JSON.stringify(approvedBefore)} after=${JSON.stringify(approvedAfter)} read=${JSON.stringify(approvedRead.body)}`,
        approvedRead.body.items?.[0]?.state === "approved" &&
            !("expiresAt" in (approvedRead.body.items?.[0] ?? {})) &&
            JSON.stringify(approvedBefore) === JSON.stringify(approvedAfter)
            ? "PASS"
            : "FAIL",
    );

    for (const live of ["dispatching", "dispatch_unknown"]) {
        psql(
            `UPDATE approval_requests SET state = '${live}' WHERE request_id = '${requestId}' ` +
                `AND state IN ('approved','rejected','expired','pending')`,
        );
        const folded = await readWaitingMouth(request, "approval", runId);
        record(
            `fold ${live} → wire pending`,
            "wire state=pending",
            JSON.stringify(folded.body.items ?? []),
            folded.body.items?.[0]?.state === "pending" ? "PASS" : "FAIL",
        );
    }

    psql(
        `UPDATE approval_requests SET state = 'pending', decided_at = NULL, ` +
            `expires_at = now() - interval '1 minute' WHERE request_id = '${requestId}'`,
    );
    const expiredRead = await readWaitingMouth(request, "approval", runId);
    const expiredRow = psqlScalar(
        `SELECT state FROM approval_requests WHERE request_id = '${requestId}'`,
    );
    record(
        "overdue pending is lazily settled to expired",
        "wire state=expired and the row is settled",
        `wire=${JSON.stringify(expiredRead.body.items ?? [])} db=${expiredRow}`,
        expiredRead.body.items?.[0]?.state === "expired" && expiredRow === "expired"
            ? "PASS"
            : "FAIL",
    );
    record(
        "fixture disclosure",
        "dispatching/dispatch_unknown/expired rows were staged by psql UPDATE (fixture), not by the product dispatch path",
        "labelled: C4's criterion is the read mouth's behaviour for those states; producing them organically needs a dispatch failpoint",
        "PASS",
    );

    sse.close();
    const failed = checks.filter((check) => check.status === "FAIL").length;
    writeRunFile("C4", { status: failed ? "FAIL" : "PASS", runId, requestId, checks });
    expect(
        checks.filter((check) => check.status === "FAIL"),
        JSON.stringify(checks, null, 2),
    ).toHaveLength(0);
}
