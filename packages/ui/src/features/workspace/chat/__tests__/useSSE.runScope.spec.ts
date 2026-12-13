import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";
import { setActivePinia, createPinia } from "pinia";
import { flushPromises } from "@vue/test-utils";
import { chatTransport } from "@/services/chatTransport";
import type * as useSSEModule from "../composables/useSSE.ts";
import type { ChatTransportOptions, ChatTransportState } from "@/services/chatTransport";
import type * as transportModule from "@/services/chatTransport";
import { useSSE, parseParticipantEnvelope } from "../composables/useSSE.ts";
import { useChatStore } from "../stores/chat.ts";
import { clearTransportLive } from "../transportLive";

const SESSION_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    BRANCH_ID = "11111111-1111-4111-8111-111111111111",
    RUN_ID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
    REQUEST_ID = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";

vi.mock("@/services/chatTransport", () => ({
    chatTransport: {
        sendMessages: vi
            .fn<typeof transportModule.chatTransport.sendMessages>()
            .mockResolvedValue(undefined),
        stop: vi.fn<typeof transportModule.chatTransport.stop>(),
        getState: vi
            .fn<typeof transportModule.chatTransport.getState>()
            .mockReturnValue({ isConnected: false, isConnecting: false } as ChatTransportState),
    },
}));

function createTransportController() {
    let onopen: ChatTransportOptions["onopen"],
        onmessage: ChatTransportOptions["onmessage"],
        onerror: ChatTransportOptions["onerror"],
        onclose: ChatTransportOptions["onclose"];

    vi.mocked(chatTransport.sendMessages).mockImplementation(
        (_sessionId: string, options: ChatTransportOptions) => {
            onopen = options.onopen;
            onmessage = options.onmessage;
            onerror = options.onerror;
            onclose = options.onclose;
            return Promise.resolve();
        },
    );

    return {
        get handlers() {
            return { onopen, onmessage, onerror, onclose };
        },
        simulateOpen(response = new Response(null, { status: 200 })) {
            return onopen?.(response);
        },
        simulateMessage(event: string, data: string) {
            return onmessage?.({ id: "", event, data });
        },
        simulateError(message: string) {
            return onerror?.(new Error(message));
        },
        simulateClose() {
            return onclose?.();
        },
    };
}

beforeEach(() => {
    setActivePinia(createPinia());
    vi.mocked(chatTransport.sendMessages).mockClear();
    vi.mocked(chatTransport.stop).mockClear();
    localStorage.clear();
    clearTransportLive();
});

afterEach(() => {
    vi.unstubAllGlobals();
});

// ── Run scope on the persistent session stream ─────────────────────────────

// 每个 run 一个作用域（同一 session 流上两条并发 run）。

// 参与者归因信封：wire 上的 participantId 解析。

/**
 * wire 契约 —— **省略**与**显式空集**必须区分。
 * CP `ChatToTargets.isExplicitEmpty` 只认显式 `[]` 才抑制；按 `length > 0` 判会把
 * 用户「清空收件人」的意图吞成「没提收件人」，真栈因此仍 fanOut。
 */
/**
 * `toParticipantIds: []` 与**非空 `cc`** 必须**两键同存**。
 *
 * <p>TO 三态用例（省略 / 显式空）没有 cc 参与 ⇒ 「清空 TO 但保留 CC」在 body 上
 * 到底长什么样没有断言。这条补的是组合格：CP 的抑制分支会同时看到
 * `isExplicitEmpty(to)` 与非空 `cc`。</p>
 */

describe("useSSE run scope", () => {
    it("opens a new assistant bubble for the next turn on the same connection", async () => {
        const transport = createTransportController(),
            onStart = vi.fn<NonNullable<useSSEModule.SSECallbacks["onStart"]>>(),
            onToken = vi.fn<NonNullable<useSSEModule.SSECallbacks["onToken"]>>(),
            { connect } = useSSE(SESSION_ID);
        connect({ onStart, onToken });
        await flushPromises();
        await transport.simulateOpen();

        await transport.simulateMessage("token", JSON.stringify({ content: "first " }));
        await transport.simulateMessage("token", JSON.stringify({ content: "reply" }));
        expect(onStart).toHaveBeenCalledTimes(1);

        // `done` terminates the run, not the connection (openapi.yaml:1466-1467).
        await transport.simulateMessage("done", JSON.stringify({}));
        await transport.simulateMessage("token", JSON.stringify({ content: "second reply" }));

        expect(onStart).toHaveBeenCalledTimes(2);
        expect(onToken).toHaveBeenLastCalledWith("second reply", undefined, undefined);
    });

    it("opens a fresh bubble for a token of a different run on the same stream", async () => {
        const transport = createTransportController(),
            onStart = vi.fn<NonNullable<useSSEModule.SSECallbacks["onStart"]>>(),
            { connect } = useSSE(SESSION_ID);
        connect({ onStart });
        await flushPromises();
        await transport.simulateOpen();

        await transport.simulateMessage("token", JSON.stringify({ content: "a", runId: RUN_ID }));
        await transport.simulateMessage("token", JSON.stringify({ content: "b", runId: RUN_ID }));
        expect(onStart).toHaveBeenCalledTimes(1);

        // Tokens carry the producing run (openapi.yaml:1505-1509); a different run id is
        // the next turn's bubble even if this connection never saw its terminal event.
        await transport.simulateMessage(
            "token",
            JSON.stringify({ content: "c", runId: REQUEST_ID }),
        );
        expect(onStart).toHaveBeenCalledTimes(2);
    });

    it("reopens the run scope after context_overflow_retry so the retry renders", async () => {
        const transport = createTransportController(),
            onStart = vi.fn<NonNullable<useSSEModule.SSECallbacks["onStart"]>>(),
            onToken = vi.fn<NonNullable<useSSEModule.SSECallbacks["onToken"]>>(),
            { connect } = useSSE(SESSION_ID);
        connect({ onStart, onToken });
        await flushPromises();
        await transport.simulateOpen();

        await transport.simulateMessage("token", JSON.stringify({ content: "folded" }));
        expect(onStart).toHaveBeenCalledTimes(1);

        // The CP retries the run in place: no new POST, same connection.
        await transport.simulateMessage(
            "context_overflow_retry",
            JSON.stringify({ runId: RUN_ID, message: "retrying" }),
        );
        await transport.simulateMessage("token", JSON.stringify({ content: "retried reply" }));

        expect(onStart).toHaveBeenCalledTimes(2);
        expect(onToken).toHaveBeenLastCalledWith("retried reply", undefined, undefined);
    });

    it("does not let a late done from another run close the live scope", async () => {
        const transport = createTransportController(),
            onStart = vi.fn<NonNullable<useSSEModule.SSECallbacks["onStart"]>>(),
            { connect } = useSSE(SESSION_ID);
        connect({ onStart });
        await flushPromises();
        await transport.simulateOpen();

        await transport.simulateMessage(
            "token",
            JSON.stringify({ content: "live", runId: RUN_ID }),
        );
        await transport.simulateMessage("done", JSON.stringify({ runId: REQUEST_ID }));
        await transport.simulateMessage(
            "token",
            JSON.stringify({ content: "more", runId: RUN_ID }),
        );

        expect(onStart).toHaveBeenCalledTimes(1);
    });
});

describe("useSSE per-run scopes", () => {
    it("routes interleaved tokens of two concurrent runs by runId and keeps both bubbles", async () => {
        const transport = createTransportController(),
            onStart = vi.fn<NonNullable<useSSEModule.SSECallbacks["onStart"]>>(),
            onToken = vi.fn<NonNullable<useSSEModule.SSECallbacks["onToken"]>>(),
            onDone = vi.fn<NonNullable<useSSEModule.SSECallbacks["onDone"]>>(),
            { connect, isStreaming } = useSSE(SESSION_ID);
        connect({ onStart, onToken, onDone });
        await flushPromises();
        await transport.simulateOpen();

        // cap=2: run A and run B write at the same time. Each token names its run.
        await transport.simulateMessage("token", JSON.stringify({ content: "a1", runId: RUN_ID }));
        await transport.simulateMessage(
            "token",
            JSON.stringify({ content: "b1", runId: REQUEST_ID }),
        );
        await transport.simulateMessage("token", JSON.stringify({ content: "a2", runId: RUN_ID }));
        await transport.simulateMessage(
            "token",
            JSON.stringify({ content: "b2", runId: REQUEST_ID }),
        );

        expect(onStart).toHaveBeenCalledTimes(2);
        expect(onStart).toHaveBeenNthCalledWith(1, RUN_ID);
        expect(onStart).toHaveBeenNthCalledWith(2, REQUEST_ID);
        // The routing key is what the view uses to pick the bubble — no token crosses runs.
        expect(onToken.mock.calls.map((call) => [call[0], call[2]])).toEqual([
            ["a1", RUN_ID],
            ["b1", REQUEST_ID],
            ["a2", RUN_ID],
            ["b2", REQUEST_ID],
        ]);
        expect(isStreaming.value).toBe(true);

        // done(run A) finalizes A only; B is still streaming and the session stays busy.
        await transport.simulateMessage(
            "done",
            JSON.stringify({ outcome: "success", runId: RUN_ID }),
        );
        expect(onDone).toHaveBeenLastCalledWith("success", RUN_ID, undefined);
        expect(isStreaming.value).toBe(true);

        await transport.simulateMessage(
            "token",
            JSON.stringify({ content: "b3", runId: REQUEST_ID }),
        );
        expect(onStart).toHaveBeenCalledTimes(2);

        await transport.simulateMessage(
            "done",
            JSON.stringify({ outcome: "success", runId: REQUEST_ID }),
        );
        expect(isStreaming.value).toBe(false);
    });

    it("keeps a runId-less fallback scope from swallowing a runId-carrying run", async () => {
        const transport = createTransportController(),
            onStart = vi.fn<NonNullable<useSSEModule.SSECallbacks["onStart"]>>(),
            onToken = vi.fn<NonNullable<useSSEModule.SSECallbacks["onToken"]>>(),
            { connect } = useSSE(SESSION_ID);
        connect({ onStart, onToken });
        await flushPromises();
        await transport.simulateOpen();

        // Agent-level helper event without a runId → fallback scope.
        await transport.simulateMessage("token", JSON.stringify({ content: "legacy" }));
        // A real run starting while the fallback scope is live gets its own bubble.
        await transport.simulateMessage("token", JSON.stringify({ content: "b1", runId: RUN_ID }));
        await transport.simulateMessage("token", JSON.stringify({ content: "b2", runId: RUN_ID }));

        expect(onStart).toHaveBeenCalledTimes(2);
        expect(onStart).toHaveBeenNthCalledWith(1, undefined);
        expect(onStart).toHaveBeenNthCalledWith(2, RUN_ID);
        expect(onToken.mock.calls.map((call) => [call[0], call[2]])).toEqual([
            ["legacy", undefined],
            ["b1", RUN_ID],
            ["b2", RUN_ID],
        ]);
    });
});

describe("parseParticipantEnvelope", () => {
    it("returns the attributed participant id when CP stamped one", () => {
        expect(parseParticipantEnvelope('{"content":"hi","participantId":"p-1"}')).toBe("p-1");
    });

    it("returns null for an explicitly producer-less event", () => {
        expect(parseParticipantEnvelope('{"status":"done","participantId":null}')).toBeNull();
    });

    it("returns undefined when the envelope carries no attribution at all", () => {
        // Unknown must stay unknown: callers skip the fast path and never fill in a responder.
        expect(parseParticipantEnvelope('{"content":"hi"}')).toBeUndefined();
        expect(parseParticipantEnvelope("not json")).toBeUndefined();
    });
});

describe("tool_result 权威 status 与 refusalCode", () => {
    async function seedToolCall() {
        const transport = createTransportController(),
            { connect } = useSSE(SESSION_ID);
        connect();
        await flushPromises();

        await transport.simulateMessage(
            "tool_call",
            JSON.stringify({
                type: "tool_call",
                tool: "spawn_agent",
                arguments: { prompt: "child" },
                run_id: RUN_ID,
                toolCallId: "tc-refused-1",
            }),
        );

        return transport;
    }

    function liveCall() {
        return useChatStore().getMessages(SESSION_ID)[0].toolCalls?.[0];
    }

    it("trusts the event status so a withheld body no longer reads as completed", async () => {
        const transport = await seedToolCall();

        await transport.simulateMessage(
            "tool_result",
            JSON.stringify({
                type: "tool_result",
                tool: "spawn_agent",
                // The withheld body is exactly what used to be sniffed as "completed".
                result: "Tool result withheld from durable history because no checkpoint-safe output schema is registered.",
                status: "failed",
                refusalCode: "DELEGATION_LIMIT_EXCEEDED",
                run_id: RUN_ID,
                toolCallId: "tc-refused-1",
            }),
        );

        expect(liveCall()).toMatchObject({
            id: "tc-refused-1",
            status: "failed",
            refusalCode: "DELEGATION_LIMIT_EXCEEDED",
        });
        expect(liveCall()?.result).toContain("withheld");
    });

    it("falls back to the legacy text sniff when the event carries no status", async () => {
        const transport = await seedToolCall();

        await transport.simulateMessage(
            "tool_result",
            JSON.stringify({
                type: "tool_result",
                tool: "spawn_agent",
                result: "Tool error: DELEGATION_LIMIT_EXCEEDED",
                run_id: RUN_ID,
                toolCallId: "tc-refused-1",
            }),
        );

        expect(liveCall()?.status).toBe("failed");
        expect(liveCall()?.refusalCode).toBeUndefined();
    });

    it("drops a malformed refusalCode so it can never render as a reason", async () => {
        const transport = await seedToolCall();

        await transport.simulateMessage(
            "tool_result",
            JSON.stringify({
                type: "tool_result",
                tool: "spawn_agent",
                result: "withheld",
                status: "failed",
                refusalCode: "delegation limit exceeded",
                run_id: RUN_ID,
                toolCallId: "tc-refused-1",
            }),
        );

        expect(liveCall()?.refusalCode).toBeUndefined();
        expect(liveCall()?.status).toBe("failed");
    });
});

describe("useSSE · TO 载荷的省略与显式空集", () => {
    async function sendWith(toParticipantIds?: string[]) {
        const fetchMock = vi
            .fn<(input: string, init?: RequestInit) => Promise<Response>>()
            .mockResolvedValue({ ok: true, json: async () => ({ runId: RUN_ID }) } as Response);
        vi.stubGlobal("fetch", fetchMock);
        const sse = useSSE(SESSION_ID);
        await sse.sendMessage({ content: "hello", branchId: BRANCH_ID, toParticipantIds });
        await flushPromises();
        const init = fetchMock.mock.calls[0]?.[1];
        return JSON.parse(String(init?.body)) as Record<string, unknown>;
    }

    it("显式空集 ⇒ 请求体带 toParticipantIds: []", async () => {
        const body = await sendWith([]);
        expect(Object.prototype.hasOwnProperty.call(body, "toParticipantIds")).toBe(true);
        expect(body.toParticipantIds).toEqual([]);
        expect(Object.hasOwn(body, "toolMode")).toBe(false);
    });

    it("未提供 ⇒ 请求体不含该键（旧单响应者路径）", async () => {
        const body = await sendWith(undefined);
        expect(Object.prototype.hasOwnProperty.call(body, "toParticipantIds")).toBe(false);
    });
});

describe("useSSE · 显式空 TO 与非空 CC 的 body 组合", () => {
    const CC_PARTICIPANT_ID = "part-agent-beta";

    it("to: [] + cc: [x] ⇒ body 两键同存", async () => {
        const fetchMock = vi
            .fn<(input: string, init?: RequestInit) => Promise<Response>>()
            .mockResolvedValue({ ok: true, json: async () => ({ runId: RUN_ID }) } as Response);
        vi.stubGlobal("fetch", fetchMock);
        const sse = useSSE(SESSION_ID);
        await sse.sendMessage({
            content: "hello",
            branchId: BRANCH_ID,
            cc: [CC_PARTICIPANT_ID],
            toParticipantIds: [],
        });
        await flushPromises();
        const body = JSON.parse(String(fetchMock.mock.calls[0]?.[1]?.body)) as Record<
            string,
            unknown
        >;
        expect(
            Object.prototype.hasOwnProperty.call(body, "toParticipantIds"),
            "显式空集必须发（省略 = 没提收件人）",
        ).toBe(true);
        expect(body.toParticipantIds).toEqual([]);
        expect(body.cc).toEqual([CC_PARTICIPANT_ID]);
    });
});
