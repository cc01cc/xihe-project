/**
 * 测试用例：复现 Xihe 前端的报错
 *
 * 这些测试断言"正确行为"，当前代码有 bug 所以测试应该失败。
 * 修复后这些测试应该通过。
 */
import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { i18n } from "../../../../i18n";
import { chatTransport } from "@/services/chatTransport";
import type { ChatTransportOptions, ChatTransportState } from "@/services/chatTransport";
import { useSSE } from "../composables/useSSE.ts";

const BRANCH_ID = "00000000-0000-0000-0000-000000000001";

/**
 * 这条用例要的是「发出去的 JSON 正文」。
 *
 * <p>fetch 的 `body` 静态类型是 `BodyInit | null`，直接 `JSON.parse` 会被拒；
 * 这里把它收敛成 string（不是断言 string），不是 string 就直接暴露成失败。</p>
 */
function sentJson(options: RequestInit | undefined): Record<string, unknown> {
    const body = options?.body;
    if (typeof body !== "string") throw new Error(`请求体是 ${typeof body}，不是 JSON 字符串`);
    const parsed: Record<string, unknown> = JSON.parse(body);
    return parsed;
}

vi.mock("@/services/chatTransport", () => ({
    chatTransport: {
        sendMessages: vi.fn<typeof chatTransport.sendMessages>().mockResolvedValue(undefined),
        stop: vi.fn<typeof chatTransport.stop>(),
        getState: vi
            .fn<typeof chatTransport.getState>()
            .mockReturnValue({ isConnected: false, isConnecting: false } as ChatTransportState),
    },
}));

beforeEach(() => {
    vi.clearAllMocks();
    localStorage.clear();
});

afterEach(() => {
    vi.unstubAllGlobals();
});

// Bug 1: /chat Content-Type mismatch — useSSE 发送 FormData，后端期望 JSON
describe("/chat sends a JSON body, not FormData", () => {
    it("sendMessage should send JSON body, not FormData", async () => {
        const fetchSpy = vi.fn<(input: string, init?: RequestInit) => Promise<Response>>(() =>
            Promise.resolve({ ok: true } as Response),
        );
        vi.stubGlobal("fetch", fetchSpy);

        const { sendMessage } = useSSE("test-session");
        await sendMessage({ content: "Hello world", branchId: BRANCH_ID });

        const [endpoint, options] = fetchSpy.mock.calls[0],
            body = options?.body;

        expect(endpoint).toBe("/api/v1/chat");
        expect(body).not.toBeInstanceOf(FormData);
        expect(typeof body).toBe("string");
        const parsed = sentJson(options);
        expect(parsed.content).toBe("Hello world");
        expect(parsed.sessionId).toBe("test-session");
        expect(parsed.branchId).toBe(BRANCH_ID);
    });

    it("sendMessage should set Content-Type: application/json", async () => {
        const fetchSpy = vi.fn<(input: string, init?: RequestInit) => Promise<Response>>(() =>
            Promise.resolve({ ok: true } as Response),
        );
        vi.stubGlobal("fetch", fetchSpy);

        const { sendMessage } = useSSE("test-session");
        await sendMessage({ content: "Hello", branchId: BRANCH_ID });

        const [, options] = fetchSpy.mock.calls[0],
            headers = new Headers(options?.headers);
        expect(headers.get("Content-Type")).toBe("application/json");
    });
});

// The telemetry batch intentionally posts to the same-instance CP endpoint;
// the central TLM relay stays server-side gated
// (logging.centralTelemetryEnabled + XIHE_TLM_* deployment config).
describe("telemetry batch targets the local CP endpoint", () => {
    it("logger.flush posts the batch to /api/v1/telemetry/logs with the JWT", async () => {
        localStorage.setItem("xihe-token", "test-jwt-token");
        const fetchSpy = vi
            .fn<(input: string, init?: RequestInit) => Promise<Response>>()
            .mockResolvedValue({ ok: true, status: 200 } as Response);
        vi.stubGlobal("fetch", fetchSpy);

        const { logger } = await import("../../../../lib/logger");
        logger.info("telemetry contract check");
        await logger.flush();

        expect(fetchSpy).toHaveBeenCalledTimes(1);
        const [endpoint, options] = fetchSpy.mock.calls[0];
        expect(endpoint).toBe("/api/v1/telemetry/logs");
        expect(options?.headers).toMatchObject({ Authorization: "Bearer test-jwt-token" });
    });
});

// Bug 3: /events SSE connection — token is sent via header and query fallback
describe("/events carries the token on the SSE connection", () => {
    it("SSE connection should send token via Authorization header", async () => {
        localStorage.setItem("xihe-token", "test-jwt-token");

        const { connect } = useSSE("test-session");
        connect();

        expect(vi.mocked(chatTransport.sendMessages)).toHaveBeenCalledWith(
            "test-session",
            expect.objectContaining({
                url: "/api/v1/events?sessionId=test-session",
                headers: expect.objectContaining({
                    Authorization: "Bearer test-jwt-token",
                    "X-XH-SSE-Connection-Id": expect.any(String),
                }),
            }),
        );
    });
});

// Bug 4: attachments 必须以 fileId[] 形式随 /chat JSON 发送
describe("sends attachments as a fileId array in the /chat JSON body", () => {
    it("sendMessage with attachments should send JSON with fileIds", async () => {
        const fetchSpy = vi.fn<(input: string, init?: RequestInit) => Promise<Response>>(() =>
            Promise.resolve({ ok: true } as Response),
        );
        vi.stubGlobal("fetch", fetchSpy);

        const { sendMessage } = useSSE("test-session");
        await sendMessage({
            content: "Analyze this",
            branchId: BRANCH_ID,
            attachments: ["file-id-1"],
        });

        const [, options] = fetchSpy.mock.calls[0],
            body = options?.body;

        expect(body).not.toBeInstanceOf(FormData);
        expect(typeof body).toBe("string");
        const parsed = sentJson(options);
        expect(parsed.content).toBe("Analyze this");
        expect(parsed.sessionId).toBe("test-session");
        expect(parsed.stream).toBe(true);
        expect(parsed.attachments).toEqual(["file-id-1"]);
    });
});

// Bug 5: /chat 502 — error handling
describe("/chat surfaces a readable error on 502", () => {
    it("sendMessage should handle 502 and set error", async () => {
        const fetchSpy = vi
            .fn<(input: string, init?: RequestInit) => Promise<Response>>()
            .mockResolvedValue({
                ok: false,
                status: 502,
                json: () => Promise.resolve({ error: "Bad Gateway" }),
            } as Response);
        vi.stubGlobal("fetch", fetchSpy);

        const { sendMessage, error } = useSSE("test-session");
        await sendMessage({ content: "Hello", branchId: BRANCH_ID });

        // 状态码不再拼进文案（改前断言 `toContain("502")` 钉的是 `API_ERROR: API error 502`）。
        const upstreamCopy = String(error.value ?? "");
        expect(upstreamCopy).toBe(i18n.global.t("errors.requestFailed"));
        expect(upstreamCopy).not.toContain("API_ERROR");
        expect(upstreamCopy).not.toMatch(/API error \d+/);
    });
});

// Bug 6: /chat 409 — SSE disconnected then sendMessage returns 409,
//  but onError callback is not invoked and isStreaming stays true.
describe("/chat surfaces 409 when the SSE subscription is missing", () => {
    it("sendMessage should surface 409 error via onError callback from connect", async () => {
        const fetchSpy = vi
            .fn<(input: string, init?: RequestInit) => Promise<Response>>()
            .mockResolvedValue({
                ok: false,
                status: 409,
                json: () => Promise.resolve({ message: "No active SSE subscription for session" }),
            } as Response);
        vi.stubGlobal("fetch", fetchSpy);

        const onError = vi.fn<(error: unknown) => void>(),
            { connect, sendMessage, error } = useSSE("test-session");
        connect({ onError });
        await sendMessage({ content: "Hello", branchId: BRANCH_ID });

        // errors carry a stable code plus safe detail, delivered as a
        // structured payload (not a bare string).
        // 气泡里的文案只给**可读句子**，三件事一起判：可读文案在 / 不含码 / 不含英文 detail。
        // 若把「英文码 + 客户端英文兜底」钉成契约，等于允许原始异常文案上屏。
        const errorCopy = String(error.value ?? "");
        expect(errorCopy).toBe(i18n.global.t("errors.requestFailed"));
        expect(errorCopy).not.toContain("API_ERROR");
        expect(errorCopy).not.toMatch(/API error \d+/);
        expect(onError).toHaveBeenCalledWith(expect.objectContaining({ code: "API_ERROR" }));
    });

    it("sendMessage should reset streaming state on 409", async () => {
        const fetchSpy = vi
            .fn<(input: string, init?: RequestInit) => Promise<Response>>()
            .mockResolvedValue({
                ok: false,
                status: 409,
                json: () => Promise.resolve({ message: "No active SSE subscription for session" }),
            } as Response);
        vi.stubGlobal("fetch", fetchSpy);

        const { sendMessage, isStreaming } = useSSE("test-session");
        await sendMessage({ content: "Hello", branchId: BRANCH_ID });

        expect(isStreaming.value).toBe(false);
    });
});

describe("streaming lifecycle callbacks fire in order", () => {
    it("starts the content lifecycle on the first token, not on send", async () => {
        let onmessage: ChatTransportOptions["onmessage"];
        vi.mocked(chatTransport.sendMessages).mockImplementation((_sessionId, options) => {
            onmessage = options.onmessage;
            return Promise.resolve();
        });
        const fetchSpy = vi
            .fn<(input: string, init?: RequestInit) => Promise<Response>>()
            .mockResolvedValue({ ok: true, status: 202 } as Response);
        vi.stubGlobal("fetch", fetchSpy);
        const onStart = vi.fn<() => void>();

        // the assistant row is created on first content, so onStart
        // must not fire for transport status alone.
        const { connect, sendMessage } = useSSE("test-session");
        connect({ onStart });
        await sendMessage({ content: "Hello", branchId: BRANCH_ID });
        expect(onStart).not.toHaveBeenCalled();

        await onmessage?.({
            id: "",
            event: "token",
            data: JSON.stringify({ content: "Hello" }),
        });
        expect(onStart).toHaveBeenCalledTimes(1);
    });

    it("maps problem detail payloads to a visible error message", async () => {
        const fetchSpy = vi
            .fn<(input: string, init?: RequestInit) => Promise<Response>>()
            .mockResolvedValue({
                ok: false,
                status: 503,
                json: () =>
                    Promise.resolve({ code: "AGENT_UNAVAILABLE", detail: "Agent is unavailable" }),
            } as Response);
        vi.stubGlobal("fetch", fetchSpy);
        const onError = vi.fn<(error: unknown) => void>();

        const { connect, sendMessage } = useSSE("test-session");
        connect({ onError });
        await sendMessage({ content: "Hello", branchId: BRANCH_ID });

        // stable code plus safe detail in a structured payload.
        expect(onError).toHaveBeenCalledWith(
            expect.objectContaining({
                code: "AGENT_UNAVAILABLE",
                detail: expect.stringContaining("Agent"),
            }),
        );
    });
});
