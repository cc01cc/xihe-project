import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";
import { setActivePinia, createPinia } from "pinia";
import { flushPromises } from "@vue/test-utils";
import { chatTransport } from "@/services/chatTransport";
import type * as useSSEModule from "../composables/useSSE.ts";
import type { ChatTransportOptions, ChatTransportState } from "@/services/chatTransport";
import type * as transportModule from "@/services/chatTransport";
import { useSSE } from "../composables/useSSE.ts";
import { useAgentStore } from "../../../../stores/agent";
import { useAuthStore } from "../../../../stores/auth";
import { useCheckpointStore } from "../../../../stores/checkpoint";
import { clearTransportLive } from "../transportLive";
import { ApiError } from "../../../../composables/api";

const SESSION_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    RUN_ID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
    REQUEST_ID = "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
    LATE_REQUEST_ID = "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
    LOGOUT_REQUEST_ID = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
    WORKSPACE_ID = "99999999-9999-4999-8999-999999999999",
    // / Q-5：钉 clearPendingApprovals 的 epoch bump（此前全库零断言覆盖）
    OTHER_SESSION_ID = "77777777-7777-4777-8777-777777777777",
    STALE_AFTER_CLEAR_REQUEST_ID = "88888888-8888-4888-8888-888888888888",
    STALE_ON_CLEARED_STREAM_A = "12121212-1212-4121-8121-121212121212",
    STALE_ON_CLEARED_STREAM_B = "13131313-1313-4131-8131-131313131313";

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

function createFailingTransport(error: Error): void {
    vi.mocked(chatTransport.sendMessages).mockImplementation(() => Promise.reject(error));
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

describe("useSSE", () => {
    it("connect calls chatTransport.sendMessages with correct URL and session id", async () => {
        const { connect } = useSSE(SESSION_ID);
        connect();
        await flushPromises();
        expect(chatTransport.sendMessages).toHaveBeenCalledWith(
            SESSION_ID,
            expect.objectContaining({
                url: `/api/v1/events?sessionId=${SESSION_ID}`,
                headers: expect.objectContaining({
                    "X-XH-SSE-Connection-Id": expect.any(String),
                }),
            }),
        );
    });

    it("reuses the same per-tab connectionId across reconnects", async () => {
        const { connect } = useSSE(SESSION_ID);
        connect();
        await flushPromises();
        connect();
        await flushPromises();
        const connectionIds = vi
            .mocked(chatTransport.sendMessages)
            .mock.calls.map(
                (call) =>
                    (call[1] as { headers?: Record<string, string> }).headers?.[
                        "X-XH-SSE-Connection-Id"
                    ],
            );
        expect(connectionIds).toHaveLength(2);
        expect(connectionIds[0]).toBeTruthy();
        expect(connectionIds[1]).toBe(connectionIds[0]);
    });

    it("sets isConnected to true when transport opens", async () => {
        const transport = createTransportController(),
            { connect, isConnected } = useSSE(SESSION_ID);
        connect();
        await flushPromises();
        await transport.simulateOpen();
        expect(isConnected.value).toBe(true);
    });

    it("reports connected after onopen, reconnecting after a retryable close, and connected again after reopen", async () => {
        const transport = createTransportController(),
            { connect, connectionState } = useSSE(SESSION_ID);

        expect(connectionState.value).toBe("disconnected");
        connect();
        await flushPromises();
        expect(connectionState.value).toBe("reconnecting");

        await transport.simulateOpen();
        expect(connectionState.value).toBe("connected");

        await transport.simulateClose();
        expect(connectionState.value).toBe("reconnecting");

        await transport.simulateOpen();
        expect(connectionState.value).toBe("connected");
    });

    it("reports disconnected after an explicit stop and retryable errors stay reconnecting", async () => {
        const transport = createTransportController(),
            { connect, disconnect, connectionState } = useSSE(SESSION_ID);

        connect();
        await flushPromises();
        await transport.simulateOpen();
        expect(connectionState.value).toBe("connected");

        await transport.simulateError("network failure");
        expect(connectionState.value).toBe("reconnecting");

        disconnect();
        expect(connectionState.value).toBe("disconnected");
    });

    it("manual reconnect resets the session stream to reconnecting without retrying other channels", async () => {
        const transport = createTransportController(),
            { connect, reconnect, connectionState } = useSSE(SESSION_ID);

        connect();
        await flushPromises();
        await transport.simulateOpen();
        expect(connectionState.value).toBe("connected");

        reconnect();
        await flushPromises();
        expect(connectionState.value).toBe("reconnecting");
        expect(chatTransport.sendMessages).toHaveBeenLastCalledWith(
            SESSION_ID,
            expect.objectContaining({ url: `/api/v1/events?sessionId=${SESSION_ID}` }),
        );

        await transport.simulateOpen();
        expect(connectionState.value).toBe("connected");
    });

    it("reports disconnected for a terminal connection failure instead of claiming it will retry", async () => {
        const { connect, connectionState } = useSSE(SESSION_ID);
        createFailingTransport(
            new ApiError({ status: 403, code: "FORBIDDEN", requestId: "terminal-403" }),
        );

        connect();
        await flushPromises();

        expect(connectionState.value).toBe("disconnected");
    });

    it("reports initial and reconnect open as durable-state refresh signals", async () => {
        const transport = createTransportController(),
            onOpen = vi.fn<NonNullable<useSSEModule.SSECallbacks["onOpen"]>>(),
            { connect } = useSSE(SESSION_ID);
        connect({ onOpen });
        await flushPromises();
        await transport.simulateOpen();
        await transport.simulateClose();
        await transport.simulateOpen();

        expect(onOpen).toHaveBeenCalledTimes(2);
        expect(onOpen).toHaveBeenCalledWith();
    });

    it("dispatches derived_state_changed only as a refresh hint", async () => {
        const transport = createTransportController(),
            onDerivedStateChanged =
                vi.fn<NonNullable<useSSEModule.SSECallbacks["onDerivedStateChanged"]>>(),
            { connect } = useSSE(SESSION_ID);
        connect({ onDerivedStateChanged });
        await flushPromises();
        await transport.simulateMessage(
            "derived_state_changed",
            JSON.stringify({
                sessionId: "a-child-session",
                runId: "a-child-run",
                state: "success",
                at: "2026-09-27T04:00:00Z",
            }),
        );

        expect(onDerivedStateChanged).toHaveBeenCalledTimes(1);
        expect(onDerivedStateChanged).toHaveBeenCalledWith();
    });

    it("passes Authorization header from localStorage token", async () => {
        localStorage.setItem("xihe-token", "my-token");
        const { connect } = useSSE(SESSION_ID);
        connect();
        await flushPromises();
        expect(chatTransport.sendMessages).toHaveBeenCalledWith(
            SESSION_ID,
            expect.objectContaining({
                url: `/api/v1/events?sessionId=${SESSION_ID}`,
                headers: expect.objectContaining({
                    Authorization: "Bearer my-token",
                    "X-XH-SSE-Connection-Id": expect.any(String),
                }),
            }),
        );
    });

    it("emits tokens via onToken callback", async () => {
        const transport = createTransportController(),
            { connect } = useSSE(SESSION_ID),
            onToken = vi.fn<NonNullable<useSSEModule.SSECallbacks["onToken"]>>();
        connect({ onToken });
        await flushPromises();
        await transport.simulateMessage("token", JSON.stringify({ content: "hello" }));
        expect(onToken).toHaveBeenCalledWith("hello", undefined, undefined);
    });

    it("does not start content lifecycle before the first token", async () => {
        const transport = createTransportController(),
            { connect } = useSSE(SESSION_ID),
            onStart = vi.fn<NonNullable<useSSEModule.SSECallbacks["onStart"]>>();
        connect({ onStart });
        await flushPromises();

        await transport.simulateMessage("status", JSON.stringify({ status: "thinking" }));
        expect(onStart).not.toHaveBeenCalled();

        await transport.simulateMessage("token", JSON.stringify({ content: "hello" }));
        expect(onStart).toHaveBeenCalledTimes(1);
    });

    it("emits status via onStatus callback", async () => {
        const transport = createTransportController(),
            { connect } = useSSE(SESSION_ID),
            onStatus = vi.fn<NonNullable<useSSEModule.SSECallbacks["onStatus"]>>();
        connect({ onStatus });
        await flushPromises();
        await transport.simulateMessage("status", JSON.stringify({ status: "executing" }));
        expect(onStatus).toHaveBeenCalledWith("executing");
    });

    it("preserves nested policy evidence on approval requests", async () => {
        const transport = createTransportController(),
            { connect } = useSSE(SESSION_ID);
        connect();
        await flushPromises();

        const policy = {
            effect: "ask",
            sourceLayer: "workspace",
            matchedRule: null,
            reason: "No matching allow rule",
            mode: "manual",
            modeAtGrant: "manual",
            actionClass: "write",
            shape: "structured",
        };
        await transport.simulateMessage(
            "approval_request",
            JSON.stringify({
                requestId: REQUEST_ID,
                runId: RUN_ID,
                sessionId: SESSION_ID,
                workspaceId: WORKSPACE_ID,
                tool: "write_file",
                action: "write file",
                details: "/README.md",
                argumentsHash:
                    "sha256:0000000000000000000000000000000000000000000000000000000000000000",
                state: "pending",
                replayed: true,
                policy,
            }),
        );

        expect(useAgentStore().agentState.pendingApprovals[0]).toMatchObject({
            requestId: REQUEST_ID,
            runId: RUN_ID,
            sessionId: SESSION_ID,
            workspaceId: WORKSPACE_ID,
            argumentsHash:
                "sha256:0000000000000000000000000000000000000000000000000000000000000000",
            state: "pending",
            replayed: true,
            policy,
        });
    });

    it("merges run_checkpoint events into the checkpoint store", async () => {
        const transport = createTransportController(),
            { connect } = useSSE(SESSION_ID);
        connect();
        await flushPromises();

        await transport.simulateMessage(
            "run_checkpoint",
            JSON.stringify({
                runId: RUN_ID,
                sessionId: SESSION_ID,
                state: "captured",
                changedCount: 5,
                sliceRef: "refs/xihe/workspace/slice-a",
                revert: null,
            }),
        );

        const record = useCheckpointStore().getEvent(RUN_ID);
        expect(record?.state).toBe("captured");
        expect(record?.changedCount).toBe(5);
        expect(record?.sessionId).toBe(SESSION_ID);
    });

    it("drops run_checkpoint events that belong to another session", async () => {
        const transport = createTransportController(),
            { connect } = useSSE(SESSION_ID);
        connect();
        await flushPromises();

        await transport.simulateMessage(
            "run_checkpoint",
            JSON.stringify({
                runId: RUN_ID,
                sessionId: "some-other-session",
                state: "captured",
                changedCount: 5,
            }),
        );

        expect(useCheckpointStore().getEvent(RUN_ID)).toBeUndefined();
    });

    it("drops late approval events after the agent store epoch changes", async () => {
        const transport = createTransportController(),
            { connect } = useSSE(SESSION_ID);
        connect();
        await flushPromises();
        useAgentStore().reset();

        await transport.simulateMessage(
            "approval_request",
            JSON.stringify({
                requestId: LATE_REQUEST_ID,
                runId: RUN_ID,
                sessionId: SESSION_ID,
                workspaceId: WORKSPACE_ID,
                tool: "write_file",
                action: "write file",
                details: "/README.md",
                state: "pending",
            }),
        );

        expect(useAgentStore().agentState.pendingApprovals).toEqual([]);
    });

    it("drops late approval events after logout cleanup resets the agent store", async () => {
        const transport = createTransportController(),
            { connect } = useSSE(SESSION_ID);
        connect();
        await flushPromises();
        useAuthStore().logout();

        await transport.simulateMessage(
            "approval_request",
            JSON.stringify({
                requestId: LOGOUT_REQUEST_ID,
                runId: RUN_ID,
                sessionId: SESSION_ID,
                workspaceId: WORKSPACE_ID,
                tool: "write_file",
                action: "write file",
                details: "/README.md",
                state: "pending",
            }),
        );

        expect(useAgentStore().agentState.pendingApprovals).toEqual([]);
    });

    // ── / Q-5 ────────────────────────────────────────────────────────────────────────
    // 上面两条钉的是 reset 这条 bump 路径。clearPendingApprovals（agent.ts:424-439，
    // ws-less 路由 / 无工作区上下文时 AppLayout 走的就是它）**同样** invalidateAllApprovalEpochs，
    // 但 2026-11-18 实测查下来：全库 grep 在产品代码外 0 命中 ⇒ 这条语义此前**没有任何断言覆盖**，
    // 谁删掉那行都不会有门红。下面三条把它钉住；**语义未改，只补断言**。
    // 范围按实测写：它清的是**全 store**（所有会话 summaries/pending/resolved/decision promises + scope）
    // ⇒ 失效范围必须也是全局，**断言不许收窄成「只失效当前会话」**。

    it("drops late approval events after clearPendingApprovals clears the pending projection", async () => {
        const transport = createTransportController(),
            { connect } = useSSE(SESSION_ID);
        connect();
        await flushPromises();

        // 前置：审批卡必须先真的出现过，否则「不得复活」会被「根本没出现过」蒙过去。
        await transport.simulateMessage(
            "approval_request",
            JSON.stringify({
                requestId: REQUEST_ID,
                runId: RUN_ID,
                sessionId: SESSION_ID,
                workspaceId: WORKSPACE_ID,
                tool: "write_file",
                action: "write file",
                details: "/README.md",
                state: "pending",
            }),
        );
        expect(useAgentStore().agentState.pendingApprovals.map((a) => a.requestId)).toEqual([
            REQUEST_ID,
        ]);

        useAgentStore().clearPendingApprovals();
        expect(useAgentStore().agentState.pendingApprovals).toEqual([]);

        // 旧连接（捕获的是清空前的 epoch）随后迟到的同一类帧：不得把卡复活。
        await transport.simulateMessage(
            "approval_request",
            JSON.stringify({
                requestId: STALE_AFTER_CLEAR_REQUEST_ID,
                runId: RUN_ID,
                sessionId: SESSION_ID,
                workspaceId: WORKSPACE_ID,
                tool: "write_file",
                action: "write file",
                details: "/README.md",
                state: "pending",
            }),
        );
        expect(useAgentStore().agentState.pendingApprovals).toEqual([]);
    });

    it("invalidates the approval epoch of every session when the pending projection is cleared", () => {
        const agentStore = useAgentStore(),
            connectedEpoch = agentStore.getApprovalEpoch(SESSION_ID),
            otherEpoch = agentStore.getApprovalEpoch(OTHER_SESSION_ID);
        // 前置：两条会话此刻都算「当前」，否则下面的失效没有信息量。
        expect(agentStore.isApprovalEpochCurrent(SESSION_ID, connectedEpoch)).toBe(true);
        expect(agentStore.isApprovalEpochCurrent(OTHER_SESSION_ID, otherEpoch)).toBe(true);

        agentStore.clearPendingApprovals();

        // 清全局 ⇒ 失效全局。收窄成按会话就是改语义，这条断言拦的正是那次改动。
        expect(agentStore.isApprovalEpochCurrent(SESSION_ID, connectedEpoch)).toBe(false);
        expect(agentStore.isApprovalEpochCurrent(OTHER_SESSION_ID, otherEpoch)).toBe(false);
    });

    it("drops late approval events on every live session stream after the projection is cleared", async () => {
        // 两条会话各有一条活连接（真栈里对应两个 tab / 两个会话页），必须**都**丢帧。
        const handlers = new Map<string, NonNullable<ChatTransportOptions["onmessage"]>>(),
            sendMessages = vi.mocked(chatTransport.sendMessages);
        sendMessages.mockImplementation((sessionId: string, options: ChatTransportOptions) => {
            if (options.onmessage) handlers.set(sessionId, options.onmessage);
            return Promise.resolve();
        });
        useSSE(SESSION_ID).connect();
        useSSE(OTHER_SESSION_ID).connect();
        await flushPromises();
        expect(handlers.size).toBe(2);

        // **清空前**取引用：清空会触发重建，重建后的连接属于新上下文，它的帧本来就该被接受。
        const staleStreamA = handlers.get(SESSION_ID)!,
            staleStreamB = handlers.get(OTHER_SESSION_ID)!,
            connectsBefore = sendMessages.mock.calls.length;

        useAgentStore().clearPendingApprovals();

        await staleStreamA({
            id: "",
            event: "approval_request",
            data: JSON.stringify({
                requestId: STALE_ON_CLEARED_STREAM_A,
                runId: RUN_ID,
                sessionId: SESSION_ID,
                workspaceId: WORKSPACE_ID,
                tool: "write_file",
                action: "write file",
                details: "/README.md",
                state: "pending",
            }),
        });
        await staleStreamB({
            id: "",
            event: "approval_request",
            data: JSON.stringify({
                requestId: STALE_ON_CLEARED_STREAM_B,
                runId: RUN_ID,
                sessionId: OTHER_SESSION_ID,
                workspaceId: WORKSPACE_ID,
                tool: "write_file",
                action: "write file",
                details: "/README.md",
                state: "pending",
            }),
        });
        await flushPromises();

        expect(useAgentStore().agentState.pendingApprovals).toEqual([]);
        // 丢帧不是终点：两条流都必须重建（同一口径同样适用于这条 bump 路径）。
        expect(sendMessages.mock.calls.length).toBe(connectsBefore + 2);
    });

    it("rebuilds the session stream when the approval epoch changes", async () => {
        const transport = createTransportController(),
            onDerivedStateChanged =
                vi.fn<NonNullable<useSSEModule.SSECallbacks["onDerivedStateChanged"]>>(),
            { connect } = useSSE(SESSION_ID);
        connect({ onDerivedStateChanged });
        await flushPromises();
        const connectsBefore = vi.mocked(chatTransport.sendMessages).mock.calls.length;
        // 真栈实测的时序：会话深链首屏先 connect（捕获 epoch 0:0），随后 AppLayout 的 hydration
        // watch 调 agentStore.reset（epoch 1:0）。旧写法此后把每一帧都丢掉 ⇒ 整条 SSE 永久失聪，
        // 父会话的 anchor 状态永远停在 running。
        useAgentStore().reset();

        await transport.simulateMessage(
            "derived_state_changed",
            JSON.stringify({
                sessionId: SESSION_ID,
                runId: RUN_ID,
                state: "active",
                at: new Date().toISOString(),
            }),
        );
        await flushPromises();

        // 旧上下文那一帧**仍然丢弃**（既有断言不放宽），但连接必须重建。
        expect(onDerivedStateChanged).not.toHaveBeenCalled();
        expect(vi.mocked(chatTransport.sendMessages).mock.calls.length).toBe(connectsBefore + 1);
    });

    it("emits done via onDone callback and stops streaming flag", async () => {
        const transport = createTransportController(),
            { connect, isStreaming } = useSSE(SESSION_ID),
            onDone = vi.fn<NonNullable<useSSEModule.SSECallbacks["onDone"]>>();
        connect({ onDone });
        await flushPromises();
        await transport.simulateMessage("done", "");
        expect(onDone).toHaveBeenCalled();
        expect(isStreaming.value).toBe(false);
    });

    it("passes agentContextTruncation from the done payload", async () => {
        const transport = createTransportController(),
            { connect } = useSSE(SESSION_ID),
            onDone = vi.fn<NonNullable<useSSEModule.SSECallbacks["onDone"]>>();
        connect({ onDone });
        await flushPromises();

        // 真实 wire 形状（Agent `Truncation.to_wire`，从 bl-293 分支源码核对，不手造字段名）。
        const marker = {
            droppedMessages: 500,
            droppedBytes: 123456,
            keptMessages: 2000,
            keptBytes: 987654,
            limitMessages: 2000,
            limitBytes: 8 * 1024 * 1024,
            strategy: "newestKeep",
        };
        await transport.simulateMessage(
            "done",
            JSON.stringify({ outcome: "success", runId: RUN_ID, agentContextTruncation: marker }),
        );

        expect(onDone).toHaveBeenLastCalledWith("success", RUN_ID, marker);
    });

    it("passes undefined truncation when the done payload has no key (not all-zero)", async () => {
        const transport = createTransportController(),
            { connect } = useSSE(SESSION_ID),
            onDone = vi.fn<NonNullable<useSSEModule.SSECallbacks["onDone"]>>();
        connect({ onDone });
        await flushPromises();
        await transport.simulateMessage(
            "done",
            JSON.stringify({ outcome: "success", runId: RUN_ID }),
        );
        expect(onDone).toHaveBeenLastCalledWith("success", RUN_ID, undefined);
    });

    it("emits error via onError callback when connect fails", async () => {
        vi.mocked(chatTransport.sendMessages).mockRejectedValueOnce(new Error("connect failed"));
        const { connect } = useSSE(SESSION_ID),
            onError = vi.fn<NonNullable<useSSEModule.SSECallbacks["onError"]>>();
        connect({ onError });
        await flushPromises();
        expect(onError).toHaveBeenCalledWith(
            expect.objectContaining({
                code: "SSE_CONNECTION_FAILED",
                detail: "connect failed",
            }),
        );
    });

    it("does not emit transport retry errors via onError callback", async () => {
        const transport = createTransportController(),
            { connect } = useSSE(SESSION_ID),
            onError = vi.fn<NonNullable<useSSEModule.SSECallbacks["onError"]>>();
        connect({ onError });
        await flushPromises();
        await transport.simulateError("network failure");
        await transport.simulateError("network failure");
        expect(onError).not.toHaveBeenCalled();
    });

    it("stops transport on disconnect", () => {
        const { disconnect } = useSSE(SESSION_ID);
        disconnect();
        expect(chatTransport.stop).toHaveBeenCalledWith(SESSION_ID);
    });
});
