import { describe, it, expect, beforeEach, vi } from "vitest";
import { setActivePinia, createPinia } from "pinia";
import { api } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import { useChatStore } from "../stores/chat.ts";
import type { MessagePart } from "../../../../types";

/**
 * `GET /chat/runs/{id}` 的读面投影。夹具必须给全 required 字段：budget face 是 CP 的
 * 只读投影，`null` 表示「未记录」（V174 之前的 Run），不是 0。
 */
type RunStatusResponse = Awaited<ReturnType<typeof api.getChatRunStatus>>;

/** 只拼接带 `content` 的 part（`citation` 只有 index，不参与正文）。 */
function partsText(parts: MessagePart[] | undefined): string {
    return (parts ?? []).map((part) => ("content" in part ? part.content : "")).join("");
}

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getChatRunStatus: vi.fn<typeof apiModule.api.getChatRunStatus>(),
            getPendingApprovals: vi
                .fn<typeof apiModule.api.getPendingApprovals>()
                .mockResolvedValue([]),
        },
    };
});

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    sessionStorage.clear();
});

// run 状态视图：停泊、恢复与终态。

// 每个 run 一个活气泡。

describe("refreshRunRecovery tri-state", () => {
    const SESSION_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        RUN_ID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        NEW_RUN_ID = "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
        OLD_RUN_ID = "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
        REQUEST_ID_1 = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
        REQUEST_ID_2 = "ffffffff-ffff-4fff-8fff-ffffffffffff",
        TERMINAL_REQUEST_ID = "99999999-9999-4999-8999-999999999999";

    beforeEach(() => {
        setActivePinia(createPinia());
        vi.clearAllMocks();
    });

    async function mockStatus(status: string, extra: Partial<RunStatusResponse> = {}) {
        const { api: reloadedApi } = await import("../../../../composables/api");
        const statusResponse: RunStatusResponse = {
            runId: RUN_ID,
            sessionId: SESSION_ID,
            origin: "user_submission",
            status,
            leaseExpired: false,
            pendingApprovals: [],
            tokenCount: null,
            budgetConsumed: null,
            runMaxTokens: null,
            runMaxTokensCeiling: null,
            budgetAccounting: null,
            ...extra,
        };
        vi.mocked(reloadedApi.getChatRunStatus).mockResolvedValue(statusResponse);
    }

    it("resumed when run awaits approval; replays approvals into agent store", async () => {
        await mockStatus("awaiting_approval", {
            pendingApprovals: [
                {
                    requestId: REQUEST_ID_1,
                    runId: RUN_ID,
                    sessionId: SESSION_ID,
                    tool: "write_file",
                    action: "a",
                    details: "d",
                },
            ],
        });
        vi.mocked(api.getPendingApprovals).mockResolvedValueOnce([
            {
                sessionId: SESSION_ID,
                workspaceId: "workspace-a",
                count: 1,
                oldestRequestedAt: "2026-10-08T00:00:00Z",
            },
        ]);
        const store = useChatStore();
        await store.refreshRunRecovery(SESSION_ID, RUN_ID);
        expect(store.runRecovery[SESSION_ID]?.state).toBe("resumed");
        const { useAgentStore } = await import("../../../../stores/agent");
        expect(
            useAgentStore().agentState.pendingApprovals.some((a) => a.requestId === REQUEST_ID_1),
        ).toBe(true);
    });

    it("resumed when a failed run carries an ambiguous outcome with a pending approval", async () => {
        await mockStatus("failed", {
            terminalOutcome: "ambiguous",
            pendingApprovals: [
                {
                    requestId: REQUEST_ID_2,
                    runId: RUN_ID,
                    sessionId: SESSION_ID,
                    tool: "write_file",
                    action: "a",
                    details: "d",
                },
            ],
        });
        vi.mocked(api.getPendingApprovals).mockResolvedValueOnce([
            {
                sessionId: SESSION_ID,
                workspaceId: "workspace-a",
                count: 1,
                oldestRequestedAt: "2026-10-08T00:00:00Z",
            },
        ]);
        const store = useChatStore();
        await store.refreshRunRecovery(SESSION_ID, RUN_ID);
        expect(store.runRecovery[SESSION_ID]?.state).toBe("resumed");
        const { useAgentStore } = await import("../../../../stores/agent");
        expect(
            useAgentStore().agentState.pendingApprovals.some((a) => a.requestId === REQUEST_ID_2),
        ).toBe(true);
    });

    it("cancelled for terminal run states", async () => {
        await mockStatus("cancelled");
        const store = useChatStore();
        await store.refreshRunRecovery(SESSION_ID, RUN_ID);
        expect(store.runRecovery[SESSION_ID]?.state).toBe("cancelled");
    });

    it("presents the loop-guard reason for a failed RUN_NO_PROGRESS run", async () => {
        await mockStatus("failed", { errorCode: "RUN_NO_PROGRESS" });
        const store = useChatStore();
        await store.refreshRunRecovery(SESSION_ID, RUN_ID);
        expect(store.runRecovery[SESSION_ID]?.state).toBe("failed");
        expect(store.runRecovery[SESSION_ID]?.message).toContain("检测到重复或无进展动作");
        expect(store.runRecovery[SESSION_ID]?.message).toContain("接续本次会话");
    });

    it("presents the budget reason for a failed RUN_BUDGET_EXHAUSTED run", async () => {
        await mockStatus("failed", { errorCode: "RUN_BUDGET_EXHAUSTED" });
        const store = useChatStore();
        await store.refreshRunRecovery(SESSION_ID, RUN_ID);
        expect(store.runRecovery[SESSION_ID]?.state).toBe("failed");
        expect(store.runRecovery[SESSION_ID]?.message).toContain("累计预算上限");
    });

    it("materializes a terminal error bubble for a failed run that never opened SSE", async () => {
        await mockStatus("failed", { errorCode: "RAG_PROFILE_UNAVAILABLE" });
        const store = useChatStore();
        await store.refreshRunRecovery(SESSION_ID, RUN_ID);
        const errorMessage = store
            .getMessages(SESSION_ID)
            .find((message) => message.runId === RUN_ID && message.errorCode);
        expect(errorMessage?.errorCode).toBe("RAG_PROFILE_UNAVAILABLE");
        expect(errorMessage?.runStatus).toBe("failed");
        expect(errorMessage?.terminalOutcome).toBe("error");
    });

    it("expires the local approval when a ChatRun is cancelled", async () => {
        const { useAgentStore } = await import("../../../../stores/agent"),
            agent = useAgentStore(),
            store = useChatStore();
        agent.addApprovalRequest({
            requestId: TERMINAL_REQUEST_ID,
            runId: RUN_ID,
            sessionId: SESSION_ID,
            tool: "write_file",
            action: "write",
            details: "d",
            state: "pending",
        });
        vi.mocked(api.getPendingApprovals).mockResolvedValueOnce([
            {
                sessionId: SESSION_ID,
                workspaceId: "workspace-a",
                count: 1,
                oldestRequestedAt: "2026-10-07T00:00:00Z",
            },
        ]);
        await agent.refreshPendingApprovals();
        expect(agent.pendingApprovalCount(SESSION_ID)).toBe(1);
        store.createStreamingMessage(SESSION_ID, RUN_ID);
        store.upsertToolCall(SESSION_ID, {
            id: "tool-call-1",
            name: "start_background_process",
            arguments: "{}",
            status: "running",
        });
        await mockStatus("cancelled");
        await store.refreshRunRecovery(SESSION_ID, RUN_ID);

        expect(agent.agentState.pendingApprovals).toEqual([]);
        expect(agent.pendingApprovalCount(SESSION_ID)).toBe(0);
        expect(agent.resolvedApprovals[TERMINAL_REQUEST_ID]?.state).toBe("expired");
        expect(store.isStreaming(SESSION_ID)).toBe(false);
        const message = store.getMessages(SESSION_ID).find((item) => item.runId === RUN_ID);
        expect(message).toMatchObject({
            isStreaming: false,
            runStatus: "cancelled",
            terminalOutcome: "cancelled",
            toolCalls: [{ status: "cancelled" }],
        });
    });

    it("retry when the lease expired on a running run", async () => {
        await mockStatus("running", { leaseExpired: true });
        const store = useChatStore();
        await store.refreshRunRecovery(SESSION_ID, RUN_ID);
        expect(store.runRecovery[SESSION_ID]?.state).toBe("retry");
    });

    it("sets no banner for succeeded runs", async () => {
        await mockStatus("succeeded");
        const store = useChatStore();
        await store.refreshRunRecovery(SESSION_ID, RUN_ID);
        expect(store.runRecovery[SESSION_ID]).toBeUndefined();
    });

    it("retry when the status query fails", async () => {
        const { api: reloadedApi } = await import("../../../../composables/api");
        vi.mocked(reloadedApi.getChatRunStatus).mockRejectedValue(new Error("network down"));
        const store = useChatStore();
        await store.refreshRunRecovery(SESSION_ID, RUN_ID);
        expect(store.runRecovery[SESSION_ID]?.state).toBe("retry");
    });

    it("ignores a stale recovery response for an older run", async () => {
        const { api: reloadedApi } = await import("../../../../composables/api");
        let resolveOld: ((value: RunStatusResponse) => void) | undefined;
        vi.mocked(reloadedApi.getChatRunStatus)
            .mockImplementationOnce(
                () =>
                    new Promise((resolve) => {
                        resolveOld = resolve;
                    }),
            )
            .mockResolvedValueOnce({
                runId: NEW_RUN_ID,
                sessionId: SESSION_ID,
                origin: "user_submission",
                status: "cancelled",
                leaseExpired: false,
                pendingApprovals: [],
                tokenCount: null,
                budgetConsumed: null,
                runMaxTokens: null,
                runMaxTokensCeiling: null,
                budgetAccounting: null,
            });
        const store = useChatStore(),
            oldRequest = store.refreshRunRecovery(SESSION_ID, OLD_RUN_ID),
            newRequest = store.refreshRunRecovery(SESSION_ID, NEW_RUN_ID);
        await newRequest;
        resolveOld?.({
            runId: OLD_RUN_ID,
            sessionId: SESSION_ID,
            origin: "user_submission",
            status: "awaiting_approval",
            leaseExpired: false,
            pendingApprovals: [],
            tokenCount: null,
            budgetConsumed: null,
            runMaxTokens: null,
            runMaxTokensCeiling: null,
            budgetAccounting: null,
        });
        await oldRequest;

        expect(store.runRecovery[SESSION_ID]).toMatchObject({
            runId: NEW_RUN_ID,
            state: "cancelled",
        });
    });

    it("ignores a recovery response invalidated by a completed decision", async () => {
        const { api: reloadedApi } = await import("../../../../composables/api");
        let resolveStatus: ((value: RunStatusResponse) => void) | undefined;
        vi.mocked(reloadedApi.getChatRunStatus).mockImplementationOnce(
            () =>
                new Promise((resolve) => {
                    resolveStatus = resolve;
                }),
        );
        const store = useChatStore(),
            pending = store.refreshRunRecovery(SESSION_ID, RUN_ID);
        store.invalidateRunRecovery(SESSION_ID, RUN_ID);
        resolveStatus?.({
            runId: RUN_ID,
            sessionId: SESSION_ID,
            origin: "user_submission",
            status: "awaiting_approval",
            leaseExpired: false,
            pendingApprovals: [],
            tokenCount: null,
            budgetConsumed: null,
            runMaxTokens: null,
            runMaxTokensCeiling: null,
            budgetAccounting: null,
        });
        await pending;

        expect(store.runRecovery[SESSION_ID]).toBeUndefined();
        expect(store.getSessionRunState(SESSION_ID).status).toBe("idle");
    });

    it("keeps terminal recovery from resurrecting approvals for the run", async () => {
        const { useAgentStore } = await import("../../../../stores/agent");
        const agent = useAgentStore();
        agent.addApprovalRequest({
            requestId: TERMINAL_REQUEST_ID,
            runId: RUN_ID,
            sessionId: SESSION_ID,
            tool: "write_file",
            action: "write",
            details: "d",
            state: "pending",
        });
        await mockStatus("succeeded");
        const store = useChatStore();
        await store.refreshRunRecovery(SESSION_ID, RUN_ID);

        expect(agent.agentState.pendingApprovals).toEqual([]);
        expect(agent.resolvedApprovals[TERMINAL_REQUEST_ID]?.state).toBe("dispatch_unknown");
    });

    it("dismissRunRecovery clears the banner", async () => {
        await mockStatus("cancelled");
        const store = useChatStore();
        await store.refreshRunRecovery(SESSION_ID, RUN_ID);
        store.dismissRunRecovery(SESSION_ID);
        expect(store.runRecovery[SESSION_ID]).toBeUndefined();
    });
});

describe("run state view", () => {
    const SID = "session-0631";

    it("keeps a parked run visible until it actually starts, then clears it", () => {
        const store = useChatStore();
        expect(store.getRunQueued(SID)).toBeNull();

        store.setRunQueued(SID, { runId: "run-q", reason: "agent_down" });
        expect(store.getRunQueued(SID)).toEqual({ runId: "run-q", reason: "agent_down" });

        // First token / tool call creates the live message → the run is no longer parked.
        store.createStreamingMessage(SID, "run-q");
        expect(store.getRunQueued(SID)).toBeNull();
    });

    it("clears the parked view when a parked run terminates without ever starting", () => {
        const store = useChatStore();
        store.setRunQueued(SID, { runId: "run-q" });
        store.finalizeStreaming(SID); // no streaming message → CP never dispatched it
        expect(store.getRunQueued(SID)).toBeNull();
    });

    it("clears the parked view on a terminal error and on session reset", () => {
        const store = useChatStore();
        store.setRunQueued(SID, { runId: "run-q", reason: "agent_down" });
        store.markStreamingError(SID, { code: "RESOURCE_EXHAUSTED", detail: "quota" });
        expect(store.getRunQueued(SID)).toBeNull();

        store.setRunQueued(SID, { runId: "run-q" });
        store.clearSession(SID);
        expect(store.getRunQueued(SID)).toBeNull();
    });

    it("keeps one live status line per run and drops it at the terminal transition", () => {
        const store = useChatStore();
        store.upsertRunStatusMarker(SID, "thinking", "run-1");
        store.upsertRunStatusMarker(SID, "executing", "run-1");
        store.upsertRunStatusMarker(SID, "thinking", "run-1");

        const markers = () =>
            store
                .getMessages(SID)
                .filter((m) => m.marker === "status" && m.status !== "interrupted");
        expect(markers()).toHaveLength(1);
        expect(markers()[0].status).toBe("thinking");
        expect(markers()[0].runId).toBe("run-1");

        store.upsertRunStatusMarker(SID, "thinking", "run-2");
        expect(markers()).toHaveLength(2);

        store.createStreamingMessage(SID, "run-2");
        store.finalizeStreaming(SID);
        expect(markers()).toHaveLength(0);
    });

    it("never removes the interrupted marker: that one is history, not a live status", () => {
        const store = useChatStore();
        store.createStreamingMessage(SID, "run-1");
        store.appendToParts(SID, { type: "text", content: "partial answer" });
        store.upsertRunStatusMarker(SID, "executing", "run-1");
        // Overflow retry: the attempt is folded as `interrupted` (semantic history) …
        store.interruptForOverflowRetry(SID);
        // … and the retry attempt reaches a terminal state, which drops live status lines.
        store.createStreamingMessage(SID, "run-2");
        store.finalizeStreaming(SID);

        const interrupted = store
            .getMessages(SID)
            .filter((m) => m.marker === "status" && m.status === "interrupted");
        expect(interrupted).toHaveLength(1);
        expect(
            store
                .getMessages(SID)
                .filter((m) => m.marker === "status" && m.status !== "interrupted"),
        ).toHaveLength(0);
    });

    it("stamps the live assistant message with the attributed responder exactly once", () => {
        const store = useChatStore();
        store.createStreamingMessage(SID, "run-1");
        store.setStreamingMessageResponder(SID, "participant-a");
        // The attribution is constant per run: a later event must not overwrite it.
        store.setStreamingMessageResponder(SID, "participant-b");

        const live = store.getMessages(SID).find((m) => m.id === store.getStreamingMessageId(SID));
        expect(live?.participantId).toBe("participant-a");
    });

    it("leaves attribution unknown when CP sends none (never back-fills a participant)", () => {
        const store = useChatStore();
        store.createStreamingMessage(SID, "run-1");
        store.setStreamingMessageResponder(SID, null);

        const live = store.getMessages(SID).find((m) => m.id === store.getStreamingMessageId(SID));
        expect(live?.participantId).toBeUndefined();
    });
});

describe("useChatStore per-run bubbles", () => {
    it("keeps two concurrent runs in separate bubbles and finalizes them independently", () => {
        const store = useChatStore(),
            sessionId = "s-per-run";

        const bubbleA = store.createStreamingMessage(sessionId, "run-a"),
            bubbleB = store.createStreamingMessage(sessionId, "run-b");
        expect(bubbleA).not.toBe(bubbleB);
        expect(store.getStreamingMessageId(sessionId, "run-a")).toBe(bubbleA);
        expect(store.getStreamingMessageId(sessionId, "run-b")).toBe(bubbleB);
        expect(store.isStreaming(sessionId)).toBe(true);

        // Tokens are routed by the run they belong to: the two bubbles never share content.
        store.appendToParts(sessionId, { type: "text", content: "a1" }, "run-a");
        store.appendToParts(sessionId, { type: "text", content: "b1" }, "run-b");
        store.appendToParts(sessionId, { type: "text", content: "a2" }, "run-a");

        const messages = store.getMessages(sessionId),
            bubbleAMessage = messages.find((m) => m.id === bubbleA),
            bubbleBMessage = messages.find((m) => m.id === bubbleB);
        expect(partsText(bubbleAMessage?.parts)).toBe("a1a2");
        expect(partsText(bubbleBMessage?.parts)).toBe("b1");
        expect(bubbleAMessage?.runId).toBe("run-a");
        expect(bubbleBMessage?.runId).toBe("run-b");

        // done(run A) finalizes only A; the session keeps streaming for B.
        store.finalizeStreaming(sessionId, "run-a");
        expect(store.getStreamingMessageId(sessionId, "run-a")).toBeNull();
        expect(store.isStreaming(sessionId)).toBe(true);
        expect(store.getMessages(sessionId).find((m) => m.id === bubbleA)?.isStreaming).toBe(false);
        expect(store.getMessages(sessionId).find((m) => m.id === bubbleB)?.isStreaming).toBe(true);

        store.finalizeStreaming(sessionId, "run-b");
        expect(store.isStreaming(sessionId)).toBe(false);
        expect(store.getMessages(sessionId).find((m) => m.id === bubbleB)?.isStreaming).toBe(false);
    });

    it("adopts the 202 run id onto the fallback bubble instead of opening a second one", () => {
        const store = useChatStore(),
            sessionId = "s-adopt-per-run";

        // The first token beat the `202` body: the bubble exists in the fallback scope.
        const earlyBubble = store.createStreamingMessage(sessionId);
        store.appendToParts(sessionId, { type: "text", content: "early" });
        store.adoptRunId(sessionId, "run-late");
        expect(store.getStreamingMessageId(sessionId, "run-late")).toBe(earlyBubble);

        // The run's own tokens keep going into that same bubble, not a new one.
        store.appendToParts(sessionId, { type: "text", content: "more" }, "run-late");
        store.finalizeStreaming(sessionId, "run-late");
        const bubbles = store.getMessages(sessionId).filter((m) => m.role === "assistant");
        expect(bubbles).toHaveLength(1);
        expect(partsText(bubbles[0].parts)).toBe("earlymore");
    });

    it("routes tool calls by the CP scope runId, not the Agent run_id", () => {
        // 防复发：CP 的 camel `runId`（ChatRun id）与 Agent 的 snake `run_id`（LangChain 回调 id）
        // 不是同一个 id，禁止写成同值。tool 事件必须落到 `runId` 的活 scope，`run_id` 只作
        // `tool_call`↔`tool_result` 的归并键；否则 `done(runId)` 清不掉孤儿活 scope。
        const store = useChatStore(),
            sessionId = "s-tool-scope";

        store.upsertToolCall(
            sessionId,
            { id: "tc-1", name: "run_command", arguments: "{}", status: "running", runId: "lc" },
            "run-cp",
        );

        const bubbleId = store.getStreamingMessageId(sessionId, "run-cp");
        expect(bubbleId).not.toBeNull();
        expect(store.getStreamingMessageId(sessionId, "lc")).toBeNull();
        expect(store.getMessages(sessionId)).toHaveLength(1);
        expect(store.getMessages(sessionId)[0].runId).toBe("run-cp");
        expect(store.getMessages(sessionId)[0].toolCalls?.[0]).toMatchObject({
            id: "tc-1",
            runId: "lc",
            status: "running",
        });

        // tool_result merges into the same card through the shared Agent run_id.
        store.upsertToolCall(
            sessionId,
            { id: "tc-1", status: "completed", result: "ok", runId: "lc" },
            "run-cp",
        );
        expect(store.getMessages(sessionId)).toHaveLength(1);
        expect(store.getMessages(sessionId)[0].toolCalls).toHaveLength(1);
        expect(store.getMessages(sessionId)[0].toolCalls?.[0]).toMatchObject({
            id: "tc-1",
            status: "completed",
            result: "ok",
        });

        // done carries the CP runId and must close the scope the tool opened.
        store.finalizeStreaming(sessionId, "run-cp");
        expect(store.isStreaming(sessionId)).toBe(false);
        expect(store.getStreamingMessageId(sessionId, "run-cp")).toBeNull();
        expect(store.getStreamingMessageId(sessionId, "lc")).toBeNull();
        expect(store.getMessages(sessionId)[0].isStreaming).toBe(false);
    });
});
