import { mount } from "@vue/test-utils";
import { describe, expect, it, vi } from "vitest";
import { createPinia } from "pinia";
import { i18n } from "../../../../i18n";
import type { Message } from "../../../../types";
import type { SessionParticipantView } from "../../../../types/participant";
import MessageItem from "../components/MessageItem.vue";
import {
    MESSAGE_ONLY_NO_RECIPIENT_RECEIPT,
    type MessageWithSendReceipt,
} from "../composables/useChatSend";

// the attachment card opens the budgeted preview dialog. This spec only
// checks the entry wiring, so preview fetches are replaced with a pending promise.
vi.mock("../../composables/fileService", () => ({
    ATTACHMENT_PREVIEW_BUDGET_BYTES: 8 * 1024 * 1024,
    decodePreviewText: vi.fn<(...args: unknown[]) => string>(() => ""),
    fetchAttachmentPreview: vi.fn<(...args: unknown[]) => Promise<never>>(
        () => new Promise<never>(() => {}),
    ),
    fetchAttachmentRemainder: vi.fn<(...args: unknown[]) => Promise<never>>(),
}));

// ── Resource Governor：429 的提示必须本地化、可操作，且绝不直显英文 detail ──────

// 过程行与身份行：状态文案与空内容。

// 应答者身份：徽标与 principalId。

// Run-level status is owned by MessageList; a message row must never re-render it.

// ── (actor 徽标) ─────────────────────────────────────────────

// ── (投递语义) ───────────────────────────────────────────────

describe("MessageItem branch action", () => {
    it("emits the terminal message ID when branching from a visible message", async () => {
        const wrapper = mount(MessageItem, {
            props: {
                message: {
                    id: "message-1",
                    sessionId: "session-1",
                    role: "assistant",
                    content: "answer",
                    timestamp: "2026-09-29T00:00:00Z",
                    runId: "run-1",
                    runStatus: "succeeded",
                },
            },
            global: { plugins: [i18n, createPinia()] },
        });

        await wrapper.get('[data-testid="message-branch-button"]').trigger("click");

        expect(wrapper.emitted("branch")).toEqual([["message-1"]]);
        wrapper.unmount();
    });

    it("does not offer a branch action for an active or runless message", () => {
        const active = mount(MessageItem, {
            props: {
                message: {
                    id: "message-active",
                    sessionId: "session-1",
                    role: "assistant",
                    content: "streaming",
                    timestamp: "2026-09-29T00:00:00Z",
                    runId: "run-active",
                    runStatus: "running",
                },
            },
            global: { plugins: [i18n, createPinia()] },
        });
        const legacy = mount(MessageItem, {
            props: {
                message: {
                    id: "message-legacy",
                    sessionId: "session-1",
                    role: "assistant",
                    content: "legacy",
                    timestamp: "2026-09-29T00:00:00Z",
                },
            },
            global: { plugins: [i18n, createPinia()] },
        });

        expect(active.find('[data-testid="message-branch-button"]').exists()).toBe(false);
        expect(legacy.find('[data-testid="message-branch-button"]').exists()).toBe(false);
        active.unmount();
        legacy.unmount();
    });
});

describe("MessageItem message-only no-recipient receipt", () => {
    function mountReceipt(message: Partial<MessageWithSendReceipt> = {}) {
        return mount(MessageItem, {
            props: {
                message: {
                    id: "message-receipt",
                    sessionId: "session-1",
                    role: "user",
                    content: "plain message",
                    timestamp: "2026-12-04T00:00:00Z",
                    ...message,
                } as MessageWithSendReceipt,
            },
            global: { plugins: [i18n, createPinia()] },
        });
    }

    it("renders the saved-but-unaddressed receipt on the message row", () => {
        const wrapper = mountReceipt({
            sendReceipt: { kind: MESSAGE_ONLY_NO_RECIPIENT_RECEIPT },
        });

        const receipt = wrapper.get('[data-testid="message-send-receipt"]');
        expect(receipt.text()).toContain(i18n.global.t("chat.input.noRecipientReceipt"));
        expect(receipt.text()).toContain("仅记录");
        expect(receipt.text()).toContain(i18n.global.t("chat.input.noRecipientReceiptAction"));
        expect(wrapper.find('[data-testid="composer-no-recipient-receipt"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("emits the original content when the user asks to choose recipients again", async () => {
        const wrapper = mountReceipt({
            content: "bring this back",
            sendReceipt: { kind: MESSAGE_ONLY_NO_RECIPIENT_RECEIPT },
        });

        await wrapper.get('[data-testid="message-send-receipt-recover"]').trigger("click");

        expect(wrapper.emitted("recoverRecipients")).toEqual([["bring this back"]]);
        wrapper.unmount();
    });

    it("renders nothing without the explicit receipt or on a non-user message", () => {
        const plain = mountReceipt();
        expect(plain.find('[data-testid="message-send-receipt"]').exists()).toBe(false);
        plain.unmount();

        const assistant = mountReceipt({
            role: "assistant",
            sendReceipt: { kind: MESSAGE_ONLY_NO_RECIPIENT_RECEIPT },
        });
        expect(assistant.find('[data-testid="message-send-receipt"]').exists()).toBe(false);
        assistant.unmount();
    });
});

describe("MessageItem budget exhaustion", () => {
    function mountBudgetMessage(dimension: string | null, code = "RUN_BUDGET_EXHAUSTED") {
        return mount(MessageItem, {
            props: {
                message: {
                    id: "message-budget",
                    sessionId: "session-1",
                    role: "assistant",
                    content: "partial answer",
                    timestamp: "2026-10-12T00:00:00Z",
                    runId: "run-budget",
                    runStatus: "failed",
                    terminalOutcome: "error",
                    errorCode: code,
                    error: dimension === null ? "upstream failed" : `budgetDimension=${dimension}`,
                    retryable: false,
                },
            },
            global: { plugins: [i18n, createPinia()] },
        });
    }

    it("renders the localized turns reason with the takeover hint", () => {
        const wrapper = mountBudgetMessage("turns");

        const error = wrapper.get('[data-testid="message-error"]');
        expect(error.text()).toContain("RUN_BUDGET_EXHAUSTED");
        expect(error.text()).toContain("budgetDimension=turns");
        expect(error.text()).toContain(i18n.global.t("chat.budgetExhaustedTurns"));
        expect(wrapper.get('[data-testid="message-budget-exhausted-hint"]').text()).toContain(
            i18n.global.t("chat.budgetExhaustedHint"),
        );
        expect(wrapper.find('[data-testid="message-retry-button"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("maps the elapsed and tokens dimensions to their reasons", () => {
        const elapsed = mountBudgetMessage("elapsed");
        expect(elapsed.get('[data-testid="message-error"]').text()).toContain(
            i18n.global.t("chat.budgetExhaustedElapsed"),
        );
        elapsed.unmount();

        const tokens = mountBudgetMessage("tokens");
        expect(tokens.get('[data-testid="message-error"]').text()).toContain(
            i18n.global.t("chat.budgetExhaustedTokens"),
        );
        tokens.unmount();
    });

    it("localizes non-budget errors instead of rendering the CP detail", () => {
        const wrapper = mountBudgetMessage(null, "AGENT_STREAM_FAILED");

        const error = wrapper.get('[data-testid="message-error"]');
        // The stable code stays visible (support/debug), the sentence is the localized
        // mapping — the CP's raw English `detail` must not reach the visible surface.
        expect(error.text()).toContain("AGENT_STREAM_FAILED");
        expect(error.text()).toContain("对话流中断，请重试");
        expect(error.text()).not.toContain("upstream failed");
        expect(error.get("span").attributes("title")).toBe("upstream failed");
        expect(wrapper.find('[data-testid="message-budget-exhausted-hint"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("puts the localized copy before the stable code for a mapped target failure", () => {
        const wrapper = mountBudgetMessage(null, "PROVIDER_REQUIRED");

        const error = wrapper.get('[data-testid="message-error"]');
        expect(error.text()).toContain(i18n.global.t("errors.recoveryProviderRequired"));
        expect(error.text()).not.toContain("PROVIDER_REQUIRED");
        expect(wrapper.find('[data-testid="message-error-recovery-code"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("names the target when a multi-target round fails on that Agent", () => {
        const wrapper = mount(MessageItem, {
            props: {
                message: {
                    id: "message-worker-a-failure",
                    sessionId: "session-1",
                    role: "assistant",
                    content: "",
                    timestamp: "2026-10-12T00:00:00Z",
                    runId: "run-worker-a",
                    runStatus: "failed",
                    terminalOutcome: "error",
                    errorCode: "PROVIDER_REQUIRED",
                    error: "TO target 'WorkerA' (id) has no usable chat connection",
                },
                delivery: { to: ["WorkerA"], mentions: [], cc: [], unresolved: [] },
            },
            global: { plugins: [i18n, createPinia()] },
        });

        const prefix = wrapper.get('[data-testid="message-error-recovery-target"]');
        expect(prefix.text()).toBe(
            i18n.global.t("chat.delivery.failureTarget", { name: "WorkerA" }),
        );
        expect(wrapper.get('[data-testid="message-error-recovery-copy"]').text()).toBe(
            i18n.global.t("errors.recoveryProviderRequired"),
        );
        wrapper.unmount();
    });

    it("does not repeat the run error on the user message", () => {
        const wrapper = mount(MessageItem, {
            props: {
                message: {
                    id: "message-user-error",
                    sessionId: "session-1",
                    role: "user",
                    content: "keep looping",
                    timestamp: "2026-10-12T00:00:00Z",
                    runId: "run-budget",
                    runStatus: "failed",
                    errorCode: "RUN_BUDGET_EXHAUSTED",
                    error: "budgetDimension=turns",
                },
            },
            global: { plugins: [i18n, createPinia()] },
        });

        expect(wrapper.find('[data-testid="message-error"]').exists()).toBe(false);
        wrapper.unmount();
    });
});

describe("MessageItem no-progress terminal", () => {
    function mountNoProgressMessage(code = "RUN_NO_PROGRESS") {
        return mount(MessageItem, {
            props: {
                message: {
                    id: "message-no-progress",
                    sessionId: "session-1",
                    role: "assistant",
                    content: "partial answer",
                    timestamp: "2026-10-13T00:00:00Z",
                    runId: "run-loop",
                    runStatus: "failed",
                    terminalOutcome: "error",
                    errorCode: code,
                    error: "No progress detected (repeat)",
                    retryable: false,
                },
            },
            global: { plugins: [i18n, createPinia()] },
        });
    }

    it("renders the localized reason with the takeover hint and no retry", () => {
        const wrapper = mountNoProgressMessage();

        const error = wrapper.get('[data-testid="message-error"]');
        expect(error.text()).toContain("RUN_NO_PROGRESS");
        expect(error.text()).toContain(i18n.global.t("chat.noProgressReason"));
        expect(wrapper.get('[data-testid="message-no-progress-hint"]').text()).toContain(
            i18n.global.t("chat.budgetExhaustedHint"),
        );
        expect(wrapper.find('[data-testid="message-retry-button"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("falls back to generic localized copy for other error codes", () => {
        const wrapper = mountNoProgressMessage("PROVIDER_TEMPORARY");

        const error = wrapper.get('[data-testid="message-error"]');
        expect(error.text()).toContain("PROVIDER_TEMPORARY");
        expect(error.text()).toContain(i18n.global.t("chat.streamErrorGeneric"));
        expect(error.text()).not.toContain("No progress detected (repeat)");
        expect(wrapper.find('[data-testid="message-no-progress-hint"]').exists()).toBe(false);
        wrapper.unmount();
    });
});

describe("MessageItem RESOURCE_EXHAUSTED hint", () => {
    function mountWithError(error: Record<string, unknown>) {
        return mount(MessageItem, {
            props: {
                message: {
                    id: "message-429",
                    sessionId: "session-1",
                    role: "assistant",
                    content: "",
                    timestamp: "2026-11-02T00:00:00Z",
                    errorCode: "RESOURCE_EXHAUSTED",
                    error: "Resource exhausted: model concurrency limit reached",
                    retryable: true,
                    ...error,
                },
            },
            global: { plugins: [i18n, createPinia()] },
        });
    }

    it("renders a localized wait hint for a model limit and never the CP English detail", async () => {
        const wrapper = mountWithError({ resourceKind: "MODEL", retryAfterSeconds: 12 });
        const hint = wrapper.get('[data-testid="message-resource-exhausted"]');
        expect(hint.text()).toContain("12");
        expect(hint.text()).toContain("模型");
        // 不许直显英文 detail 原文。
        expect(wrapper.text()).not.toContain("Resource exhausted: model concurrency limit reached");
        expect(wrapper.text()).not.toContain("RESOURCE_EXHAUSTED");
        expect(
            wrapper.get('[data-testid="message-resource-exhausted-hint"]').text().length,
        ).toBeGreaterThan(0);
        wrapper.unmount();
    });

    // 错误气泡上的重试按钮曾经直接回显 i18n key（`chat.retry`），真机截图抓到。
    // 这条断言覆盖**所有**错误气泡，不只 429 —— 只要按钮文案是 key 就是缺陷。
    it("renders localized retry wording, never a raw i18n key", async () => {
        const wrapper = mountWithError({ resourceKind: "CONNECTION", retryAfterSeconds: 2 });
        const retry = wrapper.get('[data-testid="message-retry-button"]');
        expect(retry.text(), "a raw i18n key must never reach the user").not.toMatch(
            /^[a-z]+\.[a-zA-Z]+$/,
        );
        expect(retry.text()).toMatch(/重试|retry/i);
        wrapper.unmount();
    });
    // `resourceKind` 必须让用户看到**具体**是哪种资源不够；「资源」只在真的未知时才出现。
    it("renders the concrete CONNECTION wording instead of the unknown-resource fallback", async () => {
        const wrapper = mountWithError({ resourceKind: "CONNECTION", retryAfterSeconds: 2 });
        const exhausted = wrapper.get('[data-testid="message-resource-exhausted"]');
        expect(exhausted.text()).toBe("连接并发已满，约 2 秒后重试");
        expect(exhausted.text()).not.toContain("资源");
        wrapper.unmount();
    });

    it("falls back to the unknown-resource wording only when resourceKind is absent", async () => {
        const wrapper = mountWithError({ resourceKind: undefined, retryAfterSeconds: 2 });
        const exhausted = wrapper.get('[data-testid="message-resource-exhausted"]');
        expect(exhausted.text()).toContain("资源");
        wrapper.unmount();
    });
    it.each([
        ["CONNECTION", "连接"],
        ["FILE_WRITE", "文件写入"],
        ["PROCESS", "进程"],
        ["JOB", "任务"],
        ["MCP", "MCP 调用"],
    ])("names the %s resource kind in Chinese", (kind, label) => {
        const wrapper = mountWithError({ resourceKind: kind, retryAfterSeconds: 5 });
        expect(wrapper.get('[data-testid="message-resource-exhausted"]').text()).toContain(label);
        wrapper.unmount();
    });

    it("falls back to a generic retry hint when the CP sends no wait time", async () => {
        const wrapper = mountWithError({ resourceKind: "CONNECTION" });
        const text = wrapper.get('[data-testid="message-resource-exhausted"]').text();
        expect(text).toContain("连接");
        expect(text).not.toContain("秒");
        wrapper.unmount();
    });
});

describe("MessageItem live status line and empty content", () => {
    function mountLive(overrides: Record<string, unknown> = {}, isStreaming = true) {
        return mount(MessageItem, {
            props: {
                isStreaming,
                message: {
                    id: "message-live",
                    sessionId: "session-1",
                    role: "assistant",
                    content: "",
                    timestamp: "2026-11-02T00:00:00Z",
                    ...overrides,
                },
            },
            global: { plugins: [i18n, createPinia()] },
        });
    }

    it("localizes the live status line instead of hardcoding English", () => {
        const thinking = mountLive({ marker: "status", status: "thinking" }, false);
        expect(thinking.text()).toContain(i18n.global.t("chat.thinking"));
        expect(thinking.text()).not.toContain("Thinking...");
        thinking.unmount();

        const executing = mountLive({ marker: "status", status: "executing" }, false);
        expect(executing.text()).toContain(i18n.global.t("chat.toolStatus.running"));
        expect(executing.text()).not.toContain("Executing task...");
        executing.unmount();
    });

    it("does not render an empty bubble while a tool-first run has no text yet", () => {
        // tool_call arrives before any token: no content and no parts.
        const wrapper = mountLive({ toolCalls: [] }, true);
        expect(wrapper.find('[data-slot="bubble"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("renders the bubble as soon as there is content to show", () => {
        const wrapper = mountLive({ parts: [{ type: "text", content: "partial" }] }, true);
        expect(wrapper.find('[data-slot="bubble"]').exists()).toBe(true);
        expect(wrapper.text()).toContain("partial");
        wrapper.unmount();
    });
});

describe("MessageItem responder identity", () => {
    function participant(overrides: Partial<SessionParticipantView> = {}): SessionParticipantView {
        return {
            participantId: "participant-member",
            principalKind: "AGENT",
            principalId: "principal-member",
            displayName: "Review Bot",
            role: "MEMBER",
            orderIndex: 20,
            wakePolicy: "MENTION",
            respondPolicy: "WHEN_MENTIONED",
            ...overrides,
        };
    }

    function mountMessage(message: Partial<Message> = {}, responder?: SessionParticipantView) {
        return mount(MessageItem, {
            props: {
                message: {
                    id: "message-1",
                    sessionId: "session-1",
                    role: "assistant",
                    content: "answer",
                    timestamp: "2026-11-02T00:00:00Z",
                    ...message,
                },
                ...(responder ? { responder } : {}),
            },
            global: { plugins: [i18n, createPinia()] },
        });
    }

    it("shows who answered for an agent responder: name, role badge and initials", () => {
        const wrapper = mountMessage({ participantId: "participant-member" }, participant());

        const row = wrapper.get('[data-testid="message-responder"]');
        expect(row.attributes("data-participant-id")).toBe("participant-member");
        expect(row.text()).toContain("Review Bot");
        expect(row.text()).not.toContain("participant-member"); // never a UUID
        expect(
            wrapper.get('[data-testid="message-responder-role"]').attributes("data-session-role"),
        ).toBe("MEMBER");
        // ①：缩写恰好 1 个字符 ⇒ "Review Bot" 是 "R"，不是 "RB"。
        expect(wrapper.get('[data-testid="message-responder-initials"]').text()).toBe("R");
        wrapper.unmount();
    });

    it("marks GUARD by icon, not by a new color (same discipline as ParticipantRow)", () => {
        const wrapper = mountMessage(
            { participantId: "participant-guard" },
            participant({
                participantId: "participant-guard",
                displayName: "Guard",
                role: "GUARD",
            }),
        );
        const badge = wrapper.get('[data-testid="message-responder-role"]');
        expect(badge.attributes("data-session-role")).toBe("GUARD");
        expect(badge.find("svg").exists()).toBe(true);
        wrapper.unmount();
    });

    it("treats a speakAs message as somebody else's: left side, with an identity row", () => {
        // role=user but attributed to another HUMAN participant ⇒ not mine.
        const wrapper = mountMessage(
            { role: "user", participantId: "participant-other", content: "spoken for" },
            participant({
                participantId: "participant-other",
                principalKind: "HUMAN",
                principalId: "other-user",
                displayName: "Other Human",
                selfOwned: false,
            }),
        );
        expect(wrapper.get('[data-slot="message"]').attributes("data-align")).toBe("start");
        expect(wrapper.find('[data-testid="message-responder"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("keeps the caller's own message on the right with no identity row", () => {
        const wrapper = mountMessage(
            { role: "user", participantId: "participant-self", content: "mine" },
            participant({
                participantId: "participant-self",
                principalKind: "HUMAN",
                principalId: "me",
                displayName: "Me",
                selfOwned: true,
            }),
        );
        expect(wrapper.get('[data-slot="message"]').attributes("data-align")).toBe("end");
        expect(wrapper.find('[data-testid="message-responder"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("renders no identity row for a message without attribution (never back-fills a responder)", () => {
        const wrapper = mountMessage({ participantId: undefined });
        expect(wrapper.find('[data-testid="message-responder"]').exists()).toBe(false);
        expect(wrapper.get('[data-slot="message"]').attributes("data-align")).toBe("start");
        wrapper.unmount();
    });

    it("never offers a direct retry for an ambiguous outcome, even if the wire says retryable", () => {
        const wrapper = mountMessage({
            role: "assistant",
            content: "half done",
            error: "provider uncertain",
            errorCode: "AGENT_STREAM_AMBIGUOUS",
            retryable: true,
            terminalOutcome: "ambiguous",
            runStatus: "ambiguous",
        });
        expect(wrapper.find('[data-testid="message-retry-button"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="message-ambiguous-terminal"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="message-ambiguous-terminal"]').text()).toContain(
            i18n.global.t("chat.ambiguousNoRetry"),
        );
        expect(wrapper.find('[data-testid="message-ambiguous-settings"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="message-ambiguous-new-session"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="message-ambiguous-tasks"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="message-ambiguous-tasks"]').text()).toContain(
            i18n.global.t("chat.ambiguousOpenTasks"),
        );

        const failed = mountMessage({
            role: "assistant",
            content: "boom",
            error: "provider failed",
            retryable: true,
            terminalOutcome: "error",
            runStatus: "failed",
        });
        expect(failed.find('[data-testid="message-retry-button"]').exists()).toBe(true);
        wrapper.unmount();
        failed.unmount();
    });
});

describe("MessageItem run-level ownership", () => {
    function mountMessage(message: Partial<Message>, showRetry = true) {
        return mount(MessageItem, {
            props: {
                showRetry,
                message: {
                    id: "message-terminal",
                    sessionId: "session-1",
                    role: "assistant",
                    content: "whatever the run produced",
                    timestamp: "2026-11-02T00:00:00Z",
                    ...message,
                },
            },
            global: { plugins: [i18n, createPinia()] },
        });
    }

    it("does not render run terminal or checkpoint markers", () => {
        const wrapper = mountMessage({
            runId: "run-a",
            runStatus: "failed",
            terminalOutcome: "error",
            error: "provider failed",
            errorCode: "AGENT_STREAM_FAILED",
            retryable: true,
        });

        expect(wrapper.find('[data-testid="message-terminated"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="run-checkpoint-marker"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="message-error"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("can suppress the retry action when MessageList assigns it to another message", () => {
        const message = {
            runId: "run-a",
            runStatus: "failed" as const,
            terminalOutcome: "error" as const,
            error: "provider failed",
            errorCode: "AGENT_STREAM_FAILED",
            retryable: true,
        };
        const owner = mountMessage(message);
        expect(owner.find('[data-testid="message-retry-button"]').exists()).toBe(true);
        owner.unmount();

        const suppressed = mountMessage(message, false);
        expect(suppressed.find('[data-testid="message-retry-button"]').exists()).toBe(false);
        suppressed.unmount();
    });
});
