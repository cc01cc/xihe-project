import { describe, expect, it, vi } from "vitest";

import {
    createSseFrameParser,
    createUserChannelSse,
    useUserChannelSse,
} from "../useUserChannelSSE";

/**
 * PLAN-0660 T5.6 — the `user-events` client contract (`spec/session/user-channel.md` §4).
 *
 * Pinned here: incremental frame parsing (chunks may split anywhere), the three public wire names
 * being the only ones acted on, exponential backoff 1s→2s→4s…capped, and `dispose()` really stopping
 * the loop (abort + no further callbacks) — the leak a naive SSE effect always has.
 */
describe("useUserChannelSSE", () => {
    const encoder = new TextEncoder();

    it("aborts the fetch and cancels an active reader on dispose", async () => {
        const cancel = vi.fn<() => void>();
        const onOpen = vi.fn<() => void>();
        let signal: AbortSignal | null | undefined;
        const client = createUserChannelSse({
            getToken: () => "token",
            onNotified: () => {},
            onOpen,
            fetchImpl: async (_input, init) => {
                signal = init?.signal;
                return new Response(new ReadableStream<Uint8Array>({ cancel }));
            },
        });
        client.start();
        await vi.waitFor(() => expect(onOpen).toHaveBeenCalledOnce());
        client.dispose();
        expect(signal?.aborted).toBe(true);
        expect(cancel).toHaveBeenCalledOnce();
    });

    function streamOf(chunks: string[]): ReadableStream<Uint8Array> {
        return new ReadableStream<Uint8Array>({
            start(controller) {
                for (const chunk of chunks) controller.enqueue(encoder.encode(chunk));
                controller.close();
            },
        });
    }

    it("parses frames incrementally, even when a chunk splits a frame", () => {
        const parse = createSseFrameParser();

        expect(parse('event: connected\ndata: {"serv')).toEqual([]);
        const frames = parse(
            'erTime":"t"}\n\nevent: participant_notified\ndata: {"sessionId":"s"}\n\n',
        );

        expect(frames).toHaveLength(2);
        expect(frames[0].event).toBe("connected");
        expect(frames[1]).toEqual({ event: "participant_notified", data: '{"sessionId":"s"}' });
    });

    it("handles BOM, CRLF, comments, multi-line data and an event block split across chunks", () => {
        const parse = createSseFrameParser();

        expect(parse("\uFEFF: keep-alive\r")).toEqual([]);
        expect(parse("\nevent: participant_notified\r")).toEqual([]);
        expect(parse("\nid: event-7\r\nretry: 5000\r\ndata: first line\r")).toEqual([]);
        expect(parse("\ndata: second line\r")).toEqual([]);
        expect(parse("\n")).toEqual([]);
        expect(parse("\n")).toEqual([
            {
                event: "participant_notified",
                data: "first line\nsecond line",
            },
        ]);
    });

    it("does not dispatch an event block before its blank-line terminator", () => {
        const parse = createSseFrameParser();

        expect(parse("event: connected\ndata: {}")).toEqual([]);
        expect(parse("\n")).toEqual([]);
        expect(parse("\n")).toEqual([{ event: "connected", data: "{}" }]);
    });

    it("keeps client backoff and no-replay semantics when the server sends id/retry fields", async () => {
        const delays: number[] = [];
        const fetchImpl = vi.fn<typeof fetch>(async (_input, init) => {
            const headers = new Headers(init?.headers);
            expect(headers.has("Last-Event-ID")).toBe(false);
            return new Response(
                streamOf([
                    "id: event-7\nretry: 5000\nevent: participant_notified\n" +
                        'data: {"sessionId":"s-1","participantId":"p-1"}\n\n',
                ]),
                { status: 200 },
            );
        });
        const client = createUserChannelSse({
            getToken: () => "token-1",
            onNotified: vi.fn<(sessionId: string, participantId: string) => void>(),
            fetchImpl,
            schedule: (_callback, delayMs) => {
                delays.push(delayMs);
                return delays.length;
            },
            cancel: () => undefined,
        });

        client.start();
        await vi.waitFor(() => expect(delays).toEqual([1_000]));

        expect(fetchImpl).toHaveBeenCalledTimes(1);
        client.dispose();
    });

    it("dispatches participant_notified and user_question, ignores unknown events", async () => {
        const onNotified = vi.fn<(sessionId: string, participantId: string) => void>();
        const onQuestion = vi.fn<(questionId: string, sessionId: string, state: string) => void>();
        const onAnnouncement =
            vi.fn<(announcementId: string, channelId: string, state: string) => void>();
        const onSecurityNotice = vi.fn<(notificationId: string) => void>();
        const client = createUserChannelSse({
            getToken: () => "token-1",
            onNotified,
            onQuestion,
            onAnnouncement,
            onSecurityNotice,
            fetchImpl: async () =>
                new Response(
                    streamOf([
                        'event: connected\ndata: {"serverTime":"t"}\n\n',
                        'event: some_future_event\ndata: {"x":1}\n\n',
                        'event: participant_notified\ndata: {"sessionId":"s-1","participantId":"p-1"}\n\n',
                        'event: user_question\ndata: {"questionId":"q-1","sessionId":"s-1","state":"pending"}\n\n',
                        'event: announcement_changed\ndata: {"announcementId":"a-1","channelId":"broadcast","state":"published"}\n\n',
                        'event: security_notice_created\ndata: {"notificationId":"n-1"}\n\n',
                    ]),
                    { status: 200 },
                ),
        });

        client.start();
        await vi.waitFor(() => expect(onNotified).toHaveBeenCalledTimes(1));

        expect(onNotified).toHaveBeenCalledWith("s-1", "p-1");
        expect(onQuestion).toHaveBeenCalledWith("q-1", "s-1", "pending");
        expect(onAnnouncement).toHaveBeenCalledWith("a-1", "broadcast", "published");
        expect(onSecurityNotice).toHaveBeenCalledWith("n-1");
        client.dispose();
    });

    it("fires onConnected on every handshake, so the projection refetches after a reconnect (T5.18)", async () => {
        const onConnected = vi.fn<() => void>();
        const client = createUserChannelSse({
            getToken: () => "token-1",
            onNotified: () => {},
            onConnected,
            // Every stream carries exactly one `connected` frame and then ends ⇒ the client reconnects,
            // and the second handshake must fire `onConnected` again. Backoff must be a real macrotask:
            // a microtask chain never yields the loop to `waitFor`'s polling timer (measured OOM).
            fetchImpl: async () =>
                new Response(streamOf(['event: connected\ndata: {"serverTime":"t"}\n\n']), {
                    status: 200,
                }),
            schedule: (callback) => setTimeout(callback, 0),
            cancel: (handle) => clearTimeout(handle as ReturnType<typeof setTimeout>),
        });

        client.start();
        await vi.waitFor(() => expect(onConnected.mock.calls.length).toBeGreaterThanOrEqual(2));
        client.dispose();
    });

    it("reconnects with exponential backoff capped at 30s (no replay request)", async () => {
        const delays: number[] = [];
        const callbacks: Array<() => void> = [];
        const fetchImpl = vi.fn<typeof fetch>(async () => {
            throw new Error("boom");
        });
        const client = createUserChannelSse({
            getToken: () => "token-1",
            onNotified: vi.fn<(sessionId: string, participantId: string) => void>(),
            fetchImpl,
            schedule: (callback, delayMs) => {
                delays.push(delayMs);
                callbacks.push(callback);
                return delays.length;
            },
            cancel: () => undefined,
        });

        client.start();
        await vi.waitFor(() => expect(delays).toHaveLength(1));

        // Drive the planned timer callbacks instead of calling `start()` repeatedly: `start()`
        // is now idempotent for an in-flight attempt and must not be the backoff driver.
        for (let attempt = 0; attempt < 5; attempt++) {
            callbacks.shift()?.();
            await vi.waitFor(() => expect(delays.length).toBeGreaterThan(attempt + 1));
        }

        expect(delays[0]).toBe(1_000);
        expect(delays[1]).toBe(2_000);
        expect(delays[2]).toBe(4_000);
        expect(delays[3]).toBe(8_000);
        expect(delays[4]).toBe(16_000);
        expect(delays[5]).toBe(30_000);
        expect(Math.max(...delays)).toBeLessThanOrEqual(30_000);
        client.dispose();
    });

    it("does not open a second fetch when start is called repeatedly while the first attempt is in flight", async () => {
        const fetchGate: { resolve?: (response: Response) => void } = {};
        const fetchImpl = vi.fn<typeof fetch>(
            () =>
                new Promise<Response>((resolve) => {
                    fetchGate.resolve = resolve;
                }),
        );
        const client = createUserChannelSse({
            getToken: () => "token-1",
            onNotified: vi.fn<(sessionId: string, participantId: string) => void>(),
            fetchImpl,
        });

        client.start();
        client.start();
        client.start();

        expect(fetchImpl).toHaveBeenCalledTimes(1);
        fetchGate.resolve?.(new Response("", { status: 200 }));
        client.dispose();
    });

    it("aborts the pending 429 request so a terminal subscriber limit leaves no live connection", async () => {
        const signalBox: { value: AbortSignal | null } = { value: null };
        const client = createUserChannelSse({
            getToken: () => "token-1",
            onNotified: vi.fn<(sessionId: string, participantId: string) => void>(),
            onSubscriberLimit: vi.fn<(code: string, detail: string | null) => void>(),
            fetchImpl: async (_input, init) => {
                signalBox.value = init?.signal ?? null;
                return new Response(
                    JSON.stringify({ code: "USER_CHANNEL_FULL", detail: "too many tabs" }),
                    {
                        status: 429,
                        headers: { "content-type": "application/problem+json" },
                    },
                );
            },
        });

        client.start();

        await vi.waitFor(() => expect(signalBox.value?.aborted).toBe(true));
    });

    it("stops delivering after dispose (abort + no timers left)", async () => {
        const onNotified = vi.fn<(sessionId: string, participantId: string) => void>();
        let scheduled = 0;
        const client = createUserChannelSse({
            getToken: () => "token-1",
            onNotified,
            fetchImpl: async () =>
                new Response(
                    streamOf([
                        'event: participant_notified\ndata: {"sessionId":"s-1","participantId":"p-1"}\n\n',
                    ]),
                    { status: 200 },
                ),
            schedule: () => {
                scheduled += 1;
                return scheduled;
            },
            cancel: () => undefined,
        });

        client.dispose();
        client.start();

        await new Promise((resolve) => setTimeout(resolve, 10));

        expect(onNotified).not.toHaveBeenCalled();
        expect(client.attempts()).toBe(0);
    });

    /**
     * PLAN-0660 T5.18（审计 P1）：**401 是终态 —— 必须登出，且不再重连**。
     *
     * 旧实现没有 401 分支：`!response.ok` 一律落到退避重连，于是过期 token 会被每 1s/2s/4s…
     * 重打一遍，而用户永远不会被送回登录页 —— 表现只是"用户通道一直在抖"。
     * 这条同时钉三件事：回调恰好一次、fetch 只发一次、一次重连都不排。
     */
    it("logs out and stops reconnecting on 401 (T5.18 audit P1)", async () => {
        const onUnauthorized = vi.fn<() => void>();
        const fetchImpl = vi.fn<typeof fetch>(
            async () =>
                new Response(JSON.stringify({ status: 401, code: "UNAUTHORIZED" }), {
                    status: 401,
                    headers: { "content-type": "application/problem+json" },
                }),
        );
        const delays: number[] = [];
        const client = createUserChannelSse({
            getToken: () => "expired-token",
            onNotified: vi.fn<(sessionId: string, participantId: string) => void>(),
            onUnauthorized,
            fetchImpl,
            schedule: (callback, delayMs) => {
                delays.push(delayMs);
                void callback;
                return delays.length;
            },
            cancel: () => undefined,
        });

        client.start();
        await vi.waitFor(() => expect(onUnauthorized).toHaveBeenCalledTimes(1));

        // 终态：不排重连、不重复 handshake，disposed 之后 start() 也不复活。
        expect(delays).toEqual([]);
        expect(fetchImpl).toHaveBeenCalledTimes(1);
        expect(client.attempts()).toBe(0);

        client.start();
        await new Promise((resolve) => setTimeout(resolve, 10));
        expect(delays).toEqual([]);
        expect(fetchImpl).toHaveBeenCalledTimes(1);
    });

    it("stops reconnecting on 403 without logging out", async () => {
        const onForbidden = vi.fn<(detail: string | null) => void>();
        const onUnauthorized = vi.fn<() => void>();
        const delays: number[] = [];
        const signalBox: { value: AbortSignal | null } = { value: null };
        let abortedWhileReadingDetail: boolean | null = null;
        const fetchImpl = vi.fn<typeof fetch>(async (_input, init) => {
            signalBox.value = init?.signal ?? null;
            return {
                ok: false,
                status: 403,
                body: null,
                clone: () => ({
                    json: async () => {
                        abortedWhileReadingDetail = signalBox.value?.aborted ?? null;
                        return {
                            status: 403,
                            code: "FORBIDDEN",
                            detail: "principal mismatch",
                        };
                    },
                }),
            } as unknown as Response;
        });
        const client = createUserChannelSse({
            getToken: () => "token-1",
            onNotified: vi.fn<(sessionId: string, participantId: string) => void>(),
            onForbidden,
            onUnauthorized,
            fetchImpl,
            schedule: (callback, delayMs) => {
                delays.push(delayMs);
                void callback;
                return delays.length;
            },
            cancel: () => undefined,
        });

        client.start();
        await vi.waitFor(() => expect(onForbidden).toHaveBeenCalledTimes(1));

        expect(onForbidden).toHaveBeenCalledWith("principal mismatch");
        expect(abortedWhileReadingDetail).toBe(false);
        expect(signalBox.value?.aborted).toBe(true);
        expect(onUnauthorized).not.toHaveBeenCalled();
        expect(delays).toEqual([]);
        expect(fetchImpl).toHaveBeenCalledTimes(1);
    });

    /**
     * BL-335：**上限码是持续态，不许退避重试**。
     *
     * 这条用例把"停止重连"钉在测试里：`429 USER_CHANNEL_FULL` ⇒ 回调一次 + **不再 schedule 重连**
     * （否则每 1s/2s/4s… 都去撞同一个已满通道，持续占配额，用户侧看起来只是"网络抖动"）。
     * 未来若有人把这里"优化"回退避重试，这条会红。
     */
    it("stops reconnecting on 429 USER_CHANNEL_FULL and reports the limit once", async () => {
        const delays: number[] = [];
        const onSubscriberLimit = vi.fn<(code: string, detail: string | null) => void>();
        const fetchImpl = vi.fn<typeof fetch>(
            async () =>
                new Response(
                    JSON.stringify({
                        status: 429,
                        code: "USER_CHANNEL_FULL",
                        detail: "too many tabs",
                    }),
                    { status: 429, headers: { "content-type": "application/problem+json" } },
                ),
        );
        const client = createUserChannelSse({
            getToken: () => "token-1",
            onNotified: vi.fn<(sessionId: string, participantId: string) => void>(),
            onSubscriberLimit,
            fetchImpl,
            schedule: (callback, delayMs) => {
                delays.push(delayMs);
                void callback;
                return delays.length;
            },
            cancel: () => undefined,
        });

        client.start();
        await vi.waitFor(() => expect(onSubscriberLimit).toHaveBeenCalledTimes(1));

        expect(onSubscriberLimit).toHaveBeenCalledWith("USER_CHANNEL_FULL", "too many tabs");
        // 上限不是可恢复失败：一次都不该排重连（对照上一条用例的 1s/2s/4s… 序列）。
        expect(delays).toEqual([]);
        // 再 start() 也不会复活（disposed 后的 start 是 no-op）。
        client.start();
        await new Promise((resolve) => setTimeout(resolve, 10));
        expect(delays).toEqual([]);
    });

    /** 对照：非上限的 5xx 仍走退避重连（别把"上限停连"误伤成"所有失败都停"）。 */
    it("keeps reconnecting on a plain 503 (limit handling must not swallow recoverable errors)", async () => {
        const delays: number[] = [];
        const onSubscriberLimit = vi.fn<(code: string, detail: string | null) => void>();
        const client = createUserChannelSse({
            getToken: () => "token-1",
            onNotified: vi.fn<(sessionId: string, participantId: string) => void>(),
            onSubscriberLimit,
            fetchImpl: async () => new Response("{}", { status: 503 }),
            schedule: (callback, delayMs) => {
                delays.push(delayMs);
                void callback;
                return delays.length;
            },
            cancel: () => undefined,
        });

        client.start();
        await vi.waitFor(() => expect(delays.length).toBeGreaterThan(0));

        expect(onSubscriberLimit).not.toHaveBeenCalled();
        expect(delays[0]).toBe(1_000);
        client.dispose();
    });

    /**
     * P3-4：`onConnected` 的语义是「重拉投影」，必须**每连接恰好一次**。
     *
     * 不靠"服务端只发一次 connected"这种外部巧合 —— 同一连接里重复的 `connected` 不该把投影请求
     * 翻倍（多标签页/代理解包都可能重复），而重连后必须重新回调（否则断线期间的问题永不出现）。
     * 这里用一条只发两帧 `connected` 的流钉住"同连接去重"，第二条连接挂起以免干扰计数。
     */
    it("announces connected once per connection, not once per frame (P3-4)", async () => {
        const onConnected = vi.fn<() => void>();
        let fetches = 0;
        const client = createUserChannelSse({
            getToken: () => "token-1",
            onNotified: vi.fn<(sessionId: string, participantId: string) => void>(),
            onConnected,
            fetchImpl: async () => {
                fetches += 1;
                if (fetches > 1) return new Promise<Response>(() => {});
                return new Response(
                    streamOf([
                        'event: connected\ndata: {"serverTime":"t1"}\n\n',
                        'event: connected\ndata: {"serverTime":"t2"}\n\n',
                    ]),
                    { status: 200 },
                );
            },
            schedule: (callback) => setTimeout(callback, 0),
            cancel: (handle) => clearTimeout(handle as ReturnType<typeof setTimeout>),
        });

        client.start();
        await vi.waitFor(() => expect(onConnected).toHaveBeenCalledTimes(1));
        // 两帧都在同一次 read 里派发完了：若守卫失效这里会变成 2。
        await new Promise((resolve) => setTimeout(resolve, 10));
        expect(onConnected).toHaveBeenCalledTimes(1);
        client.dispose();
    });
});

interface FakeChannel {
    name: string;
    onmessage: ((event: { data: unknown }) => void) | null;
    postMessage: (value: unknown) => void;
    close: () => void;
}

class ChannelBus {
    readonly channels: FakeChannel[] = [];

    factory = (name: string): FakeChannel => {
        const peers = this.channels;
        const channel: FakeChannel = {
            name,
            onmessage: null,
            postMessage: (value: unknown) => {
                queueMicrotask(() => {
                    for (const peer of peers) {
                        if (peer !== channel) peer.onmessage?.({ data: value });
                    }
                });
            },
            close: () => {
                const index = peers.indexOf(channel);
                if (index >= 0) peers.splice(index, 1);
            },
        };
        peers.push(channel);
        return channel;
    };
}

class FakeStorage {
    private readonly entries = new Map<string, string>();

    getItem = (key: string) => this.entries.get(key) ?? null;
    setItem = (key: string, value: string) => {
        this.entries.set(key, value);
    };
    removeItem = (key: string) => {
        this.entries.delete(key);
    };
}

function openSseStreams() {
    const controllers: ReadableStreamDefaultController<Uint8Array>[] = [];
    const encoder = new TextEncoder();
    const fetchImpl = vi.fn<typeof fetch>(async (_input, init) => {
        const body = new ReadableStream<Uint8Array>({
            start(controller) {
                controllers.push(controller);
                init?.signal?.addEventListener("abort", () => {
                    try {
                        controller.close();
                    } catch {
                        // Already closed by the test.
                    }
                });
            },
        });
        return new Response(body, { status: 200 });
    });
    return {
        fetchImpl,
        push(chunk: string) {
            const controller = controllers[controllers.length - 1];
            controller?.enqueue(encoder.encode(chunk));
        },
    };
}

describe("useUserChannelSse shared leader", () => {
    it("opens one upstream for two tabs and forwards leader frames to the follower", async () => {
        const bus = new ChannelBus();
        const storage = new FakeStorage();
        const stream = openSseStreams();
        const leaderNotified = vi.fn<(sessionId: string, participantId: string) => void>();
        const followerNotified = vi.fn<(sessionId: string, participantId: string) => void>();
        const leaderDeps = {
            locks: null,
            storage,
            channelFactory: bus.factory,
            delay: () => Promise.resolve(),
        };
        const a = useUserChannelSse({
            channelKey: "user:u-1",
            getToken: () => "token-1",
            onNotified: leaderNotified,
            fetchImpl: stream.fetchImpl,
            leaderDeps,
        });
        const b = useUserChannelSse({
            channelKey: "user:u-1",
            getToken: () => "token-1",
            onNotified: followerNotified,
            fetchImpl: stream.fetchImpl,
            leaderDeps,
        });

        a.start();
        await vi.waitFor(() => expect(a.role.value).toBe("storage-leader"));
        b.start();
        await vi.waitFor(() => expect(b.role.value).toBe("follower"));
        expect(stream.fetchImpl).toHaveBeenCalledTimes(1);

        stream.push(
            'event: participant_notified\ndata: {"sessionId":"s-1","participantId":"p-1"}\n\n',
        );

        await vi.waitFor(() => expect(followerNotified).toHaveBeenCalledTimes(1));
        expect(followerNotified).toHaveBeenCalledWith("s-1", "p-1");
        expect(leaderNotified).toHaveBeenCalledWith("s-1", "p-1");
        a.dispose();
        b.dispose();
    });

    it("promotes a follower when the leader releases its lock", async () => {
        const bus = new ChannelBus();
        const storage = new FakeStorage();
        const stream = openSseStreams();
        const leaderDeps = {
            locks: null,
            storage,
            channelFactory: bus.factory,
            delay: () => Promise.resolve(),
        };
        const leader = useUserChannelSse({
            channelKey: "user:u-2",
            getToken: () => "token-1",
            onNotified: () => {},
            fetchImpl: stream.fetchImpl,
            leaderDeps,
        });
        const follower = useUserChannelSse({
            channelKey: "user:u-2",
            getToken: () => "token-1",
            onNotified: () => {},
            fetchImpl: stream.fetchImpl,
            leaderDeps,
        });

        leader.start();
        await vi.waitFor(() => expect(leader.role.value).toBe("storage-leader"));
        follower.start();
        await vi.waitFor(() => expect(follower.role.value).toBe("follower"));

        leader.dispose();

        await vi.waitFor(() => expect(follower.role.value).toBe("storage-leader"));
        expect(stream.fetchImpl).toHaveBeenCalledTimes(2);
        follower.dispose();
    });

    it("broadcasts a terminal 429 subscriber limit to followers without reconnecting", async () => {
        const bus = new ChannelBus();
        const storage = new FakeStorage();
        const responseGate: { resolve?: (response: Response) => void } = {};
        const fetchImpl = vi.fn<typeof fetch>(
            () =>
                new Promise<Response>((resolve) => {
                    responseGate.resolve = resolve;
                }),
        );
        const leaderLimit = vi.fn<(code: string, detail: string | null) => void>();
        const followerLimit = vi.fn<(code: string, detail: string | null) => void>();
        const leaderDeps = {
            locks: null,
            storage,
            channelFactory: bus.factory,
            delay: () => Promise.resolve(),
        };
        const leader = useUserChannelSse({
            channelKey: "user:u-3",
            getToken: () => "token-1",
            onNotified: () => {},
            onSubscriberLimit: leaderLimit,
            fetchImpl,
            leaderDeps,
        });
        const follower = useUserChannelSse({
            channelKey: "user:u-3",
            getToken: () => "token-1",
            onNotified: () => {},
            onSubscriberLimit: followerLimit,
            fetchImpl,
            leaderDeps,
        });

        leader.start();
        await vi.waitFor(() => expect(leader.role.value).toBe("storage-leader"));
        follower.start();
        await vi.waitFor(() => expect(follower.role.value).toBe("follower"));

        responseGate.resolve?.(
            new Response(JSON.stringify({ code: "USER_CHANNEL_FULL", detail: "too many tabs" }), {
                status: 429,
                headers: { "content-type": "application/problem+json" },
            }),
        );

        await vi.waitFor(() => expect(followerLimit).toHaveBeenCalledTimes(1));
        expect(leaderLimit).toHaveBeenCalledWith("USER_CHANNEL_FULL", "too many tabs");
        expect(fetchImpl).toHaveBeenCalledTimes(1);
        expect(leader.isConnected.value).toBe(false);
        expect(follower.isConnected.value).toBe(false);
        leader.dispose();
        follower.dispose();
    });
});
