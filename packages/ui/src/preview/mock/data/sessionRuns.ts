/**
 * 会话 run 投影：从消息夹具推出 ChatRun 行（契约 `SessionRunSummary`）。
 *
 * <p>从 `sessions.ts` 拆出：消息级 `runStatus` 与 ChatRun `status` 是两套词表，
 * 映射与投影逻辑集中在这里，`sessions.ts` 只持有消息/会话夹具本体。</p>
 */
import { mockSessionMessages } from "./sessions";

export interface MockSessionRunRow {
    runId: string;
    sessionId: string;
    origin: "user_submission" | "spawn";
    status: string;
    terminalOutcome: string | null;
    errorCode: string | null;
    createdAt: string | null;
    terminalAt: string | null;
    waitingOnRunId: string | null;
    waitingToolCallId: string | null;
}

/**
 * 消息级 `runStatus` 与 ChatRun 的 `status` **不是同一套词表**，所以这里显式映射一次：
 * - 消息级（`SessionMessage.runStatus`，契约是自由 string）：UI 的 `runStateView` 认
 *   success / partial / cancelled / error / ambiguous；
 * - ChatRun（`SessionRunSummary.status`，契约 **enum**）：accepted / queued / running / streaming /
 *   awaiting_approval / cancelling / dispatching / succeeded / failed / partial / ambiguous / cancelled。
 * 把消息级的 "success" 直接塞进 runs 会是契约外的值 —— 那种「看起来绿」正是要避免的。
 */
const RUN_STATUS_OF_MESSAGE: Record<string, string> = {
    success: "succeeded",
    error: "failed",
    partial: "partial",
    cancelled: "cancelled",
    ambiguous: "ambiguous",
    running: "running",
};

/** 从消息夹具投影出 runs（不是另造一份互相对不上的 run 列表）。 */
export function mockSessionRuns(sessionId: string): MockSessionRunRow[] {
    const seen = new Set<string>();
    const rows: MockSessionRunRow[] = [];
    for (const message of mockSessionMessages[sessionId] ?? []) {
        const runId = message.runId;
        if (!runId || seen.has(runId)) continue;
        seen.add(runId);
        const tools = message.toolCalls ?? [];
        // 有 pending 工具卡 ⇒ 这一轮停在审批待确认（契约 enum 的 awaiting_approval）。
        const status = tools.some((tool) => tool.status === "pending")
            ? "awaiting_approval"
            : (RUN_STATUS_OF_MESSAGE[message.runStatus ?? ""] ?? "succeeded");
        const terminal = status !== "awaiting_approval" && status !== "running";
        rows.push({
            runId,
            sessionId,
            origin: "user_submission",
            status,
            terminalOutcome: message.terminalOutcome ?? null,
            errorCode: message.errorCode ?? null,
            createdAt: message.createdAt,
            terminalAt: terminal ? message.createdAt : null,
            waitingOnRunId: null,
            waitingToolCallId: null,
        });
    }
    return rows;
}

/**
 * 会话监控聚合（契约 `SessionMonitorResponse`；形状照 `e2e/mock/helpers/auth.ts:140` 对真实 CP 的留档）。
 * 静态预览没有活的传输尝试 ⇒ activity / recent / transport 计数给 0，但 **session 与 lastObservedRun
 * 从夹具投影**，不写死 "test-session"（那会让监控面板显示另一个会话）。
 */
