import { describe, it, expect, beforeEach, vi } from "vitest";
import { setActivePinia, createPinia } from "pinia";
import { toRaw } from "vue";
import { api } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import { useChatStore } from "../stores/chat.ts";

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

describe("useChatStore", () => {
    it("getMessages returns empty array for unknown session", () => {
        const store = useChatStore();
        expect(store.getMessages("nonexistent")).toEqual([]);
    });

    it("keeps branch selection scoped to each session and defaults to its root", () => {
        const store = useChatStore();
        const root = {
                branchId: "root-a",
                parentBranchId: null,
                forkPointMessageId: null,
                forkPointRunId: null,
                createdAt: "2026-09-29T00:00:00Z",
            },
            child = {
                branchId: "child-a",
                parentBranchId: "root-a",
                forkPointMessageId: "message-a",
                forkPointRunId: "run-a",
                createdAt: "2026-09-29T00:01:00Z",
            },
            otherRoot = {
                branchId: "root-b",
                parentBranchId: null,
                forkPointMessageId: null,
                forkPointRunId: null,
                createdAt: "2026-09-29T00:00:00Z",
            };

        store.setSessionBranches("session-a", [root, child]);
        store.setSessionBranches("session-b", [otherRoot]);

        expect(store.getSelectedBranchId("session-a")).toBe(root.branchId);
        expect(store.getSelectedBranchId("session-b")).toBe(otherRoot.branchId);
        expect(store.selectBranch("session-a", child.branchId)).toBe(true);
        expect(store.getSelectedBranchId("session-a")).toBe(child.branchId);
        expect(store.getSelectedBranchId("session-b")).toBe(otherRoot.branchId);
    });

    it("addMessage stores a message for a session", () => {
        const store = useChatStore(),
            msg = {
                id: "m1",
                sessionId: "s1",
                role: "user" as const,
                content: "hello",
                timestamp: new Date().toISOString(),
            };
        store.addMessage("s1", msg);
        expect(store.getMessages("s1")).toHaveLength(1);
        expect(store.getMessages("s1")[0].content).toBe("hello");
    });

    it("addMessage appends to existing messages", () => {
        const store = useChatStore();
        store.addMessage("s1", {
            id: "m1",
            sessionId: "s1",
            role: "user" as const,
            content: "first",
            timestamp: "2024-01-01",
        });
        store.addMessage("s1", {
            id: "m2",
            sessionId: "s1",
            role: "assistant" as const,
            content: "second",
            timestamp: "2024-01-01",
        });
        expect(store.getMessages("s1")).toHaveLength(2);
    });

    it("createStreamingMessage adds assistant message and tracks it", () => {
        const store = useChatStore(),
            id = store.createStreamingMessage("s1"),
            msgs = store.getMessages("s1");
        expect(msgs).toHaveLength(1);
        expect(msgs[0].role).toBe("assistant");
        expect(msgs[0].id).toBe(id);
        expect(msgs[0].isStreaming).toBe(true);
        expect(store.getStreamingMessageId("s1")).toBe(id);
        expect(store.isStreaming("s1")).toBe(true);
    });

    it("keeps streaming and run state scoped to each session", () => {
        const store = useChatStore();
        store.setSessionRunState("session-a", "awaiting_approval", "run-a");

        expect(store.isStreaming("session-a")).toBe(true);
        expect(store.getSessionRunId("session-a")).toBe("run-a");
        expect(store.isStreaming("session-b")).toBe(false);
        expect(store.getSessionRunState("session-b").status).toBe("idle");
    });

    it("upsertToolCall creates the live assistant message and merges by id", () => {
        const store = useChatStore();
        store.upsertToolCall("s1", {
            id: "tc-1",
            name: "run_command",
            arguments: "{}",
            status: "running",
        });

        let calls = store.getMessages("s1")[0].toolCalls;
        expect(store.getMessages("s1")).toHaveLength(1);
        expect(store.getStreamingMessageId("s1")).toBe(store.getMessages("s1")[0].id);
        expect(calls?.[0]).toMatchObject({ id: "tc-1", name: "run_command", status: "running" });

        store.upsertToolCall("s1", {
            id: "tc-1",
            status: "completed",
            result: "src/a.ts:1:2: error: bad",
            diagnostics: {
                items: [
                    {
                        file: "src/a.ts",
                        line: 1,
                        column: 2,
                        severity: "error",
                        kind: "compile",
                        message: "bad",
                        confidence: "high",
                    },
                ],
                total: 1,
                confidence: "high",
            },
        });

        calls = store.getMessages("s1")[0].toolCalls;
        expect(calls).toHaveLength(1);
        expect(calls?.[0]).toMatchObject({
            id: "tc-1",
            name: "run_command",
            status: "completed",
            result: "src/a.ts:1:2: error: bad",
        });
        expect(calls?.[0].diagnostics?.total).toBe(1);
    });

    it("upsertToolCall keeps tool calls after finalizeStreaming", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");
        store.upsertToolCall("s1", {
            id: "tc-1",
            name: "run_command",
            arguments: "{}",
            status: "running",
        });
        store.finalizeStreaming("s1");

        const message = store.getMessages("s1")[0];
        expect(message.isStreaming).toBe(false);
        expect(message.toolCalls).toHaveLength(1);
        expect(message.toolCalls?.[0].id).toBe("tc-1");
    });
    it("upsertToolCall reuses the active streaming message instead of creating a second", () => {
        const store = useChatStore(),
            messageId = store.createStreamingMessage("s1", "run-1");
        store.upsertToolCall("s1", {
            id: "tc-1",
            name: "run_command",
            arguments: "{}",
            status: "running",
        });

        expect(store.getMessages("s1")).toHaveLength(1);
        expect(store.getMessages("s1")[0].id).toBe(messageId);
        expect(store.getStreamingMessageId("s1")).toBe(messageId);
    });

    // `getMessages` 返回**副本**——调用方（组件/测试夹具）拿到的数组不再是 store 内部数组，
    // 这样"外部持有并改动"不会写回 store（那类污染的传播路径之一）。
    it("getMessages 每次返回新数组，改动它不写回 store", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");

        const first = store.getMessages("s1");
        const second = store.getMessages("s1");
        expect(second).not.toBe(first); // 每次新数组
        expect(second).toEqual(first); // 内容仍相等

        first.push({ id: "injected" } as never);
        expect(store.getMessages("s1")).toHaveLength(1); // 数组本身没逃逸
    });

    // 结构性护栏：终态收尾**不得就地改写**既有的消息数组/对象。
    // 这类就地写是 测试污染的结构性根因（夹具/共享对象被改后，后续用例看到脏数据）。
    // 现在它守的是"未来谁把 .filter 改成 .splice"这一种回归，不需要先做不可变重构。
    it("内部流错误清理不就地修改既有消息数组与对象", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");

        const beforeList = store.getMessages("s1");
        const beforeMessage = beforeList[0];
        // 响应式 proxy 不可克隆，先 toRaw 取回原始对象再深拷（仍是不共享引用的快照）。
        const snapshot = structuredClone(toRaw(beforeMessage));

        // 无内容 + 内部流错误码 ⇒ 走"删气泡"清理路径（chat.ts 的 INTERNAL_STREAM_ERROR_CODES 分支）。
        store.markStreamingError("s1", { code: "AGENT_STREAM_FAILED", detail: "boom" });

        expect(store.getMessages("s1")).toHaveLength(0);
        expect(beforeList).toHaveLength(1); // 旧数组未被 splice/shift 就地清空
        expect(beforeList[0]).toBe(beforeMessage); // 旧元素引用仍在原位
        expect(beforeMessage).toEqual(snapshot); // 旧对象字段也未被改写
    });

    it("clears the live session state when an internal stream error drops the empty bubble", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");
        expect(store.isStreaming("s1")).toBe(true);

        store.markStreamingError("s1", { code: "AGENT_STREAM_FAILED", detail: "boom" });

        expect(store.getMessages("s1")).toHaveLength(0);
        expect(store.isStreaming("s1")).toBe(false);
        expect(store.getSessionRunState("s1").status).toBe("idle");
    });

    it("keeps a tool-only message when the stream fails", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");
        store.upsertToolCall("s1", {
            id: "tc-1",
            name: "run_command",
            arguments: "{}",
            status: "failed",
            error: "boom",
        });
        store.markStreamingError("s1", {
            code: "AGENT_STREAM_FAILED",
            detail: "stream failed",
            outcome: "error",
        });

        const message = store.getMessages("s1")[0];
        expect(message.toolCalls).toHaveLength(1);
        expect(message.runStatus).toBe("failed");
        expect(message.terminalOutcome).toBe("error");
        expect(store.isStreaming("s1")).toBe(false);
    });

    it("loadMessages does not replace an in-flight streaming message", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");
        store.appendToParts("s1", { type: "text", content: "partial" });

        store.loadMessages("s1", [
            {
                id: "server-user",
                sessionId: "s1",
                role: "user",
                content: "hello",
                timestamp: new Date().toISOString(),
            },
        ]);

        expect(store.getMessages("s1")[0].parts).toEqual([{ type: "text", content: "partial" }]);
        expect(store.isStreaming("s1")).toBe(true);
    });

    it("retains a run's live transcript while the projection has not caught up with it", () => {
        const store = useChatStore(),
            sessionId = "s-live",
            runId = "run-live",
            timestamp = "2026-11-03T00:00:00Z";

        vi.mocked(api.getChatRunStatus).mockResolvedValue({
            runId,
            sessionId,
            origin: "user_submission",
            status: "failed",
            terminalOutcome: "partial",
            leaseExpired: false,
            pendingApprovals: [],
            tokenCount: null,
            budgetConsumed: null,
            runMaxTokens: null,
            runMaxTokensCeiling: null,
            budgetAccounting: "growth",
        });
        store.addMessage(sessionId, {
            id: "client-user",
            sessionId,
            role: "user",
            content: "try again",
            timestamp,
            runStatus: "accepted",
        });
        store.markClientOwned(sessionId, "client-user");
        // The reply's first token beat the `202` body, so it has no run id yet.
        store.createStreamingMessage(sessionId);
        store.appendToParts(sessionId, { type: "text", content: "partial response" });
        store.adoptRunId(sessionId, runId);
        store.markStreamingError(sessionId, {
            code: "PROVIDER_TEMPORARY",
            detail: "Provider temporarily unavailable",
            runId,
            retryable: true,
        });

        // The durable projection lags the terminal event and does not carry the run yet.
        store.loadMessages(sessionId, []);

        const retained = store.getMessages(sessionId);
        expect(retained).toHaveLength(2);
        expect(retained[0].content).toBe("try again");
        expect(retained[0].runId).toBe(runId);
        expect(retained[1].content).toBe("partial response");
        expect(retained[1].runId).toBe(runId);
        expect(retained[1].errorCode).toBe("PROVIDER_TEMPORARY");
        expect(retained[1].terminalOutcome).toBe("partial");
    });

    it("hands the transcript back to the projection once it carries the run", () => {
        const store = useChatStore(),
            sessionId = "s-live",
            runId = "run-live",
            timestamp = "2026-11-03T00:00:00Z";

        vi.mocked(api.getChatRunStatus).mockResolvedValue({
            runId,
            sessionId,
            origin: "user_submission",
            status: "failed",
            terminalOutcome: "partial",
            leaseExpired: false,
            pendingApprovals: [],
            tokenCount: null,
            budgetConsumed: null,
            runMaxTokens: null,
            runMaxTokensCeiling: null,
            budgetAccounting: "growth",
        });
        store.addMessage(sessionId, {
            id: "client-user",
            sessionId,
            role: "user",
            content: "try again",
            timestamp,
        });
        store.markClientOwned(sessionId, "client-user");
        store.createStreamingMessage(sessionId);
        store.appendToParts(sessionId, { type: "text", content: "partial response" });
        store.adoptRunId(sessionId, runId);
        store.markStreamingError(sessionId, {
            code: "PROVIDER_TEMPORARY",
            detail: "Provider temporarily unavailable",
            runId,
        });
        store.loadMessages(sessionId, []);
        expect(store.getMessages(sessionId)).toHaveLength(2);

        store.loadMessages(sessionId, [
            {
                id: "client-user",
                sessionId,
                role: "user",
                content: "try again",
                timestamp,
                runId,
            },
            {
                id: "server-assistant",
                sessionId,
                role: "assistant",
                content: "partial response",
                timestamp,
                runId,
                runStatus: "failed",
                errorCode: "PROVIDER_TEMPORARY",
            },
        ]);
        expect(store.getMessages(sessionId).map((message) => message.id)).toEqual([
            "client-user",
            "server-assistant",
        ]);

        // Later refreshes stay authoritative: the client copy is gone for good.
        store.loadMessages(sessionId, [
            {
                id: "server-assistant",
                sessionId,
                role: "assistant",
                content: "partial response",
                timestamp,
                runId,
            },
        ]);
        expect(store.getMessages(sessionId).map((message) => message.id)).toEqual([
            "server-assistant",
        ]);
    });

    it("does not retain local messages of a run it never started", () => {
        const store = useChatStore(),
            sessionId = "s-other";

        store.addMessage(sessionId, {
            id: "stale-local",
            sessionId,
            role: "assistant",
            content: "stale",
            timestamp: "2026-11-03T00:00:00Z",
            runId: "run-unrelated",
        });

        store.loadMessages(sessionId, []);

        expect(store.getMessages(sessionId)).toEqual([]);
    });

    it("detaches a live session so a later history load can replace it", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1", "run-1");
        store.appendToParts("s1", { type: "text", content: "partial" });

        store.detachLiveSession("s1");

        expect(store.isStreaming("s1")).toBe(false);
        expect(store.getSessionRunId("s1")).toBeUndefined();
        expect(store.getMessages("s1")).toEqual([]);
        store.loadMessages("s1", [
            {
                id: "server-assistant",
                sessionId: "s1",
                role: "assistant",
                content: "terminal response",
                timestamp: "2026-01-01T00:00:00Z",
            },
        ]);
        expect(store.getMessages("s1")[0]?.content).toBe("terminal response");
    });

    it("appendToParts appends text parts to streaming message content", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");
        store.appendToParts("s1", { type: "text", content: "Hel" });
        store.appendToParts("s1", { type: "text", content: "lo" });
        expect(store.getMessages("s1")[0].parts).toHaveLength(1);
        expect(store.getMessages("s1")[0].parts![0]).toEqual({ type: "text", content: "Hello" });
    });

    it("appendToParts appends reasoning parts separately", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");
        store.appendToParts("s1", { type: "reasoning", content: "思考中" });
        store.appendToParts("s1", { type: "text", content: "答案" });
        const parts = store.getMessages("s1")[0].parts!;
        expect(parts).toHaveLength(2);
        expect(parts[0]).toEqual({ type: "reasoning", content: "思考中" });
        expect(parts[1]).toEqual({ type: "text", content: "答案" });
    });

    it("appendToParts merges consecutive same-type parts", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");
        store.appendToParts("s1", { type: "text", content: "A" });
        store.appendToParts("s1", { type: "text", content: "B" });
        expect(store.getMessages("s1")[0].parts).toHaveLength(1);
        expect(store.getMessages("s1")[0].parts).toEqual([{ type: "text", content: "AB" }]);
    });

    it("replaceStreamingParts updates the live parser result", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");
        store.replaceStreamingParts("s1", [{ type: "text", content: "A" }]);
        expect(store.getMessages("s1")[0].parts).toEqual([{ type: "text", content: "A" }]);

        store.replaceStreamingParts("s1", [{ type: "text", content: "AB" }]);
        expect(store.getMessages("s1")[0].parts).toEqual([{ type: "text", content: "AB" }]);
    });

    it("appendToParts does nothing when no streaming message exists", () => {
        const store = useChatStore();
        store.appendToParts("s1", { type: "text", content: "orphan" });
        expect(store.getMessages("s1")).toEqual([]);
    });

    it("finalizeStreaming marks streaming message as completed", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");
        store.appendToParts("s1", { type: "text", content: "streamed content" });
        store.finalizeStreaming("s1");
        const msgs = store.getMessages("s1");
        expect(msgs[0].content).toBe("streamed content");
        expect(msgs[0].isStreaming).toBe(false);
        expect(store.isStreaming("s1")).toBe(false);
    });

    it("finalizeStreaming merges parts into content", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");
        store.appendToParts("s1", { type: "reasoning", content: "思考" });
        store.appendToParts("s1", { type: "text", content: "答案" });
        store.finalizeStreaming("s1");
        expect(store.getMessages("s1")[0].content).toBe("答案");
    });

    it("finalizeStreaming does nothing when no streaming message exists", () => {
        const store = useChatStore();
        store.finalizeStreaming("s1");
        expect(store.getMessages("s1")).toEqual([]);
    });

    it("interruptForOverflowRetry keeps visible content as interrupted (case B)", () => {
        // Retry is the official reply; prior content is folded.
        const store = useChatStore();
        store.createStreamingMessage("s1");
        store.appendToParts("s1", { type: "text", content: "partial answer before overflow" });
        store.interruptForOverflowRetry("s1");

        const messages = store.getMessages("s1"),
            assistant = messages.find((m) => m.role === "assistant");
        expect(assistant?.interrupted).toBe(true);
        expect(assistant?.runStatus).toBe("interrupted");
        expect(assistant?.content).toContain("partial answer before overflow");
        expect(messages.some((m) => m.marker === "status" && m.status === "interrupted")).toBe(
            true,
        );
        expect(store.isStreaming("s1")).toBe(false);
    });

    it("interruptForOverflowRetry drops empty streaming bubble (case A)", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");
        store.interruptForOverflowRetry("s1");
        expect(store.getMessages("s1").filter((m) => m.role === "assistant")).toEqual([]);
    });

    // 429 发生在**准入**（202 之前），此时气泡还没有任何内容。
    // 旧规则"无内容就删气泡"会把错误信息一起删掉 ⇒ 用户点发送后界面什么都不显示。
    it("keeps an admission-rejected bubble so the 429 hint can render", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");
        store.markStreamingError("s1", {
            code: "RESOURCE_EXHAUSTED",
            detail: "connection concurrency limit reached",
            retryable: true,
            outcome: "error",
            retryAfterSeconds: 2,
            resourceKind: "CONNECTION",
        });

        const messages = store.getMessages("s1");
        expect(messages, "the rejected submission must stay visible").toHaveLength(1);
        expect(messages[0].errorCode).toBe("RESOURCE_EXHAUSTED");
        expect(messages[0].retryAfterSeconds).toBe(2);
        expect(messages[0].resourceKind).toBe("CONNECTION");
        expect(store.isStreaming("s1")).toBe(false);
    });

    // 真实链路（Lead 的怀疑 1，已由 SSEStream.vue:67 证实）：占位气泡只在 `onStart`
    //（第一个 SSE 事件）里创建，而 429 发生在**准入**、根本不会有任何 SSE 事件。
    // 所以"有气泡时别删"覆盖不到真实分支 —— 这里必须覆盖"压根没有气泡"。
    it("creates an error bubble when an admission 429 arrives before any stream event", () => {
        const store = useChatStore();
        expect(store.getMessages("s1")).toEqual([]);

        store.markStreamingError("s1", {
            code: "RESOURCE_EXHAUSTED",
            detail: "connection concurrency limit reached",
            retryable: true,
            outcome: "error",
            retryAfterSeconds: 2,
            resourceKind: "CONNECTION",
        });

        const messages = store.getMessages("s1");
        expect(messages, "an admission rejection must still be visible").toHaveLength(1);
        expect(messages[0].role).toBe("assistant");
        expect(messages[0].errorCode).toBe("RESOURCE_EXHAUSTED");
        expect(messages[0].error).toBeTruthy();
        expect(messages[0].retryAfterSeconds).toBe(2);
        expect(messages[0].resourceKind).toBe("CONNECTION");
        expect(messages[0].runStatus).toBe("failed");
    });

    // 内部流哨兵在没有占位气泡时仍然什么都不创建（清理路径不变）。
    it("creates nothing for an internal stream failure without a placeholder", () => {
        const store = useChatStore();
        store.setSessionRunState("s1", "thinking", "run-1");
        store.markStreamingError("s1", {
            code: "AGENT_STREAM_FAILED",
            detail: "Agent stream failed",
            outcome: "error",
            runId: "run-1",
        });
        expect(store.getMessages("s1")).toEqual([]);
        expect(store.getSessionRunState("s1").status, "a terminal run must not stay live").toBe(
            "idle",
        );
    });
    // golden path 守卫：内部流错误（无内容）仍然走清理，别把这条规则整体废掉。
    it("removes an empty assistant for an internal stream failure", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");
        store.markStreamingError("s1", {
            code: "AGENT_STREAM_FAILED",
            detail: "Agent stream failed",
            retryable: true,
            outcome: "error",
        });
        expect(store.getMessages("s1")).toEqual([]);
        expect(store.isStreaming("s1")).toBe(false);
    });

    it("preserves ambiguous terminal state for partial content", () => {
        const store = useChatStore();
        store.createStreamingMessage("s1");
        store.appendToParts("s1", { type: "text", content: "possibly charged" });
        store.markStreamingError("s1", {
            code: "AGENT_TIMEOUT",
            detail: "Provider result is uncertain",
            retryable: false,
            outcome: "ambiguous",
        });
        const message = store.getMessages("s1")[0];
        expect(message.runStatus).toBe("ambiguous");
        expect(message.terminalOutcome).toBe("ambiguous");
        expect(message.retryable).toBe(false);
    });

    it("clearSession removes all data for a session", () => {
        const store = useChatStore();
        store.addMessage("s1", {
            id: "m1",
            sessionId: "s1",
            role: "user" as const,
            content: "x",
            timestamp: "2024-01-01",
        });
        store.setSessionBranches("s1", [
            {
                branchId: "root",
                parentBranchId: null,
                forkPointMessageId: null,
                forkPointRunId: null,
                createdAt: "2026-09-29T00:00:00Z",
            },
        ]);
        store.createStreamingMessage("s1");
        store.clearSession("s1");
        expect(store.getMessages("s1")).toEqual([]);
        expect(store.getSessionBranches("s1")).toEqual([]);
        expect(store.getSelectedBranchId("s1")).toBeUndefined();
        expect(store.getStreamingMessageId("s1")).toBeNull();
        expect(store.isStreaming("s1")).toBe(false);
    });

    it("clearAllData clears auth-only localStorage keys and resets in-memory messages", () => {
        localStorage.setItem("xihe-token", "abc");
        sessionStorage.setItem("xihe-workspace", JSON.stringify({ id: "ws-1" }));
        const store = useChatStore();
        store.addMessage("s1", {
            id: "m1",
            sessionId: "s1",
            role: "user",
            content: "hello",
            timestamp: new Date().toISOString(),
        });
        store.clearAllData();
        expect(localStorage.getItem("xihe-token")).toBeNull();
        expect(localStorage.getItem("xihe-workspace")).toBeNull();
        expect(store.getMessages("s1")).toEqual([]);
    });

    it("prepends older pages in order and dedupes by message id", () => {
        const store = useChatStore();
        const sessionId = "session-paging";
        const make = (id: string) =>
            ({
                id,
                sessionId,
                role: "user",
                content: id,
                timestamp: "2026-11-05T00:00:00Z",
            }) as unknown as Parameters<typeof store.loadMessages>[1][number];

        store.loadMessages(sessionId, [make("m3"), make("m4")]);
        store.prependMessages(sessionId, [make("m1"), make("m2"), make("m3")]);
        expect(store.getMessages(sessionId).map((message) => message.id)).toEqual([
            "m1",
            "m2",
            "m3",
            "m4",
        ]);

        // 重复 prepend（CP 游标重放/忽略 before 返回全量）不得产生重复行。
        store.prependMessages(sessionId, [make("m1"), make("m2")]);
        expect(store.getMessages(sessionId).map((message) => message.id)).toEqual([
            "m1",
            "m2",
            "m3",
            "m4",
        ]);
    });

    it("trims the oldest messages over the cap and reports the dropped count", () => {
        const store = useChatStore();
        const sessionId = "session-cap";
        const make = (index: number) =>
            ({
                id: `m${index}`,
                sessionId,
                role: "user",
                content: `m${index}`,
                timestamp: "2026-11-05T00:00:00Z",
            }) as unknown as Parameters<typeof store.loadMessages>[1][number];

        store.loadMessages(
            sessionId,
            Array.from({ length: 503 }, (_, index) => make(index)),
        );
        expect(store.trimMessages(sessionId, 500)).toBe(3);
        expect(store.getMessages(sessionId).map((message) => message.id)).toEqual(
            Array.from({ length: 500 }, (_, index) => `m${index + 3}`),
        );
        // 未超限/未知会话不丢。
        expect(store.trimMessages(sessionId, 500)).toBe(0);
        expect(store.trimMessages("missing", 500)).toBe(0);
    });
});
