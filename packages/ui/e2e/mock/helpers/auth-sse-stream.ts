/**
 * 聊天 SSE 夹具（in-page `window.fetch` 覆盖）：token / tool_call / error / done / status 的事件装配与 runId 关联，含 participantId 轮转。
 *
 * <p>由 `helpers/auth.ts` 拆分而来；入口与注册顺序的说明见 auth.ts 头注释。
 */
import type { Page } from "@playwright/test";
import type { MockAuthOptions } from "./auth-types";

export async function installMockSseStream(page: Page, options: MockAuthOptions): Promise<void> {
    if (!options.sse) return;
    await page.addInitScript(
        ({
            tokens,
            retryTokens,
            errorAfterTokens,
            delayMs,
            optionsUsage,
            holdOpen,
            participantId,
            toolCall,
        }) => {
            const originalFetch = window.fetch.bind(window);
            let streamController: ReadableStreamDefaultController<Uint8Array> | null = null,
                streamClosed = false;
            let streamReady = false,
                streamEmitted = false,
                shouldFail = Boolean(errorAfterTokens);
            /** `runId` of the latest `202 ChatRunResponse`, used to correlate SSE events. */
            let currentRunId: string | undefined;
            /**
             * `participantId` 为数组时按「第 N 次 chat POST」取第 N 项
             * （1-based），超出后保持末值 —— 让多主体线程仍能由服务端归因证明。
             */
            let streamTurn = 0;
            const currentStreamParticipant = (): string | undefined =>
                Array.isArray(participantId)
                    ? participantId[Math.min(Math.max(streamTurn - 1, 0), participantId.length - 1)]
                    : participantId;

            const encode = (value: string) => new TextEncoder().encode(value);
            const event = (name: string, data: unknown) =>
                `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
            /**
             * 装配可选的事件信封字段 —— `runId`（CP 的每条事件都带，UI 用它
             * 把 token 与 tool_call 归到同一个 run 的同一个气泡）与 `participantId`（产出主体，
             * wire 契约的 event envelope）。夹具不带 `runId` 时 tool_call 会另起一个气泡（假失败）。
             */
            const withParticipant = (data: Record<string, unknown>) => ({
                ...(currentRunId ? { runId: currentRunId } : {}),
                ...data,
                ...(currentStreamParticipant()
                    ? { participantId: currentStreamParticipant() }
                    : {}),
            });

            const emit = async () => {
                if (!streamController || streamClosed || streamEmitted) return;
                streamEmitted = true;
                try {
                    const responseTokens = shouldFail ? tokens : (retryTokens ?? tokens);
                    for (const token of responseTokens) {
                        if (delayMs > 0)
                            await new Promise((resolve) => setTimeout(resolve, delayMs));
                        if (!streamController || streamClosed) return;
                        streamController.enqueue(
                            encode(event("token", withParticipant({ content: token }))),
                        );
                    }
                    if (!streamClosed && toolCall) {
                        streamController.enqueue(
                            encode(
                                event(
                                    "tool_call",
                                    withParticipant({
                                        tool: toolCall.tool,
                                        ...(toolCall.toolCallId
                                            ? { toolCallId: toolCall.toolCallId }
                                            : {}),
                                        arguments: toolCall.arguments ?? {},
                                        ...(currentRunId ? { run_id: currentRunId } : {}),
                                    }),
                                ),
                            ),
                        );
                    }
                    if (shouldFail && errorAfterTokens) {
                        // The stream is correlated by `runId` (the one the `202` ChatRunResponse
                        // handed back). An `error` event without it cannot be attached to the
                        // assistant message, so no `message-error` banner is rendered.
                        streamController.enqueue(
                            encode(
                                event("error", {
                                    ...errorAfterTokens,
                                    ...(currentRunId ? { runId: currentRunId } : {}),
                                }),
                            ),
                        );
                        // **CP 在 `error` 之后还会发终结事件**。缺这条终结事件时客户端
                        // `useSSE` 的 `done` 分支（`:714`）永不触发，composer 停在「排队发送 / 停止生成」
                        // 态（实测快照里 textarea 仍留草稿 + `chat-queue-button` 在）。于是「接续发送」
                        // 走的是 follow-up 队列而不是直接开新 run —— 这条 spec 声称要验的行为
                        // 缺 `done` 时**根本不可能发生**。补 `done`（带 runId 收尾本 run），流仍保持打开。
                        streamController.enqueue(
                            encode(
                                event("done", {
                                    outcome: "error",
                                    ...(currentRunId ? { runId: currentRunId } : {}),
                                }),
                            ),
                        );
                        // 真实 CP 的终态还带一条 `status: idle`：`useSSE` 的 `status` 分支（`:614`）才会把
                        // `sessionRunStates` 推回 idle；只发 `done` 时 `chatStore.isStreaming()` 仍为真
                        // （`isStreaming` 把 `executing` 也算作 streaming，`chat.ts:256-264`）⇒ composer 停在
                        // 「排队发送」。实测：只补 `done` 后 `chat-queue-button` 仍在（`w10` 日志）。
                        streamController.enqueue(
                            encode(
                                event("status", {
                                    status: "idle",
                                    ...(currentRunId ? { runId: currentRunId } : {}),
                                }),
                            ),
                        );
                        // 告诉 Node 侧注册表「这条 run 已终结」，否则 `/chat/runs/{id}`
                        // 仍答 running ⇒ 客户端恢复分支把会话推回 thinking ⇒ composer 卡在排队态。
                        void (
                            globalThis as unknown as {
                                __xhMockSettleRun?: (
                                    runId: string,
                                    patch: Record<string, unknown>,
                                ) => unknown;
                            }
                        ).__xhMockSettleRun?.(currentRunId ?? "", {
                            status: "failed",
                            terminalOutcome: "error",
                            errorCode: "AGENT_STREAM_FAILED",
                        });
                        shouldFail = false;
                        streamEmitted = false;
                        return;
                    }
                    if (!streamClosed && optionsUsage) {
                        streamController.enqueue(encode(event("usage", optionsUsage)));
                    }
                    if (holdOpen) return;
                    if (!streamClosed) {
                        streamController.enqueue(encode(event("done", {})));
                        streamController.close();
                        streamClosed = true;
                    }
                } catch {
                    streamClosed = true;
                }
            };

            window.fetch = async (input, init) => {
                const requestUrl =
                    typeof input === "string"
                        ? input
                        : input instanceof Request
                          ? input.url
                          : String(input);
                if (requestUrl.includes("/api/v1/events")) {
                    streamClosed = false;
                    streamReady = false;
                    streamEmitted = false;
                    const body = new ReadableStream<Uint8Array>({
                        start(controller) {
                            streamController = controller;
                            controller.enqueue(encode("retry: 1000\n\n"));
                            if (streamReady) void emit();
                        },
                        cancel() {
                            streamClosed = true;
                            streamController = null;
                        },
                    });
                    return new Response(body, {
                        status: 200,
                        headers: { "Content-Type": "text/event-stream" },
                    });
                }

                if (
                    requestUrl.includes("/api/v1/chat") &&
                    (init?.method ?? (input instanceof Request ? input.method : "GET")) === "POST"
                ) {
                    const response = await originalFetch(input, init);
                    currentRunId = await response
                        .clone()
                        .json()
                        .then((payload: { runId?: string }) => payload?.runId)
                        .catch(() => undefined);
                    streamTurn += 1;
                    streamReady = true;
                    void emit();
                    return response;
                }

                return originalFetch(input, init);
            };
        },
        {
            tokens: options.sse.tokens,
            optionsUsage: options.sse.usage,
            retryTokens: options.sse.retryTokens,
            errorAfterTokens: options.sse.errorAfterTokens,
            delayMs: options.sse.delayMs ?? 0,
            holdOpen: options.sse.holdOpen ?? false,
            participantId: options.sse.participantId,
            toolCall: options.sse.toolCall,
        },
    );
}
