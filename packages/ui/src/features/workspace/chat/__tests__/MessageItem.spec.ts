import { mount } from "@vue/test-utils";
import { describe, expect, it, vi } from "vitest";
import { createPinia } from "pinia";
import { nextTick } from "vue";
import { i18n } from "../../../../i18n";
import type { Message } from "../../../../types";
import type { SessionParticipantView } from "../../../../types/participant";
import MessageItem from "../components/MessageItem.vue";
import type { ResolvedDelivery } from "../deliveryView";
import {
    MESSAGE_ONLY_NO_RECIPIENT_RECEIPT,
    type MessageWithSendReceipt,
} from "../composables/useChatSend";

// PLAN-0683 T2.2: the attachment card opens the budgeted preview dialog. This spec only
// checks the entry wiring, so preview fetches are replaced with a pending promise.
vi.mock("../../composables/fileService", () => ({
    ATTACHMENT_PREVIEW_BUDGET_BYTES: 8 * 1024 * 1024,
    decodePreviewText: vi.fn<(...args: unknown[]) => string>(() => ""),
    fetchAttachmentPreview: vi.fn<(...args: unknown[]) => Promise<never>>(
        () => new Promise<never>(() => {}),
    ),
    fetchAttachmentRemainder: vi.fn<(...args: unknown[]) => Promise<never>>(),
}));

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

describe("MessageItem message-only no-recipient receipt (task-1894)", () => {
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

describe("MessageItem budget exhaustion (PLAN-0492)", () => {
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

describe("MessageItem no-progress terminal (PLAN-0493)", () => {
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

// ── PLAN-0622 Resource Governor：429 的提示必须本地化、可操作，且绝不直显英文 detail ──────
describe("MessageItem RESOURCE_EXHAUSTED hint (PLAN-0622)", () => {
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

    // PLAN-0622：错误气泡上的重试按钮曾经直接回显 i18n key（`chat.retry`），真机截图抓到。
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
    // D14：`resourceKind` 必须让用户看到**具体**是哪种资源不够；「资源」只在真的未知时才出现。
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

// ── PLAN-0631 M1 (D31-07 / D31-12) ─────────────────────────────────────────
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

// ── PLAN-0631 M1-B (D31-05 / D31-08 / D31-09) ──────────────────────────────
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
        // D-1142 ①：缩写恰好 1 个字符 ⇒ "Review Bot" 是 "R"，不是 "RB"。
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

// Run-level status is owned by MessageList; a message row must never re-render it.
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

// ── PLAN-0659 T1.2 (actor 徽标) ─────────────────────────────────────────────
describe("MessageItem actor badges (PLAN-0659 T1.2)", () => {
    function participant(overrides: Partial<SessionParticipantView> = {}): SessionParticipantView {
        return {
            participantId: "part-agent-alpha",
            principalKind: "AGENT",
            principalId: "agent-alpha",
            displayName: "Agent Alpha",
            role: "MEMBER",
            orderIndex: 40,
            wakePolicy: "ALL_MESSAGES",
            respondPolicy: "ALWAYS",
            ...overrides,
        };
    }

    function mountActorMessage(
        message: Partial<Message> = {},
        options: { responder?: SessionParticipantView; showActor?: boolean } = {},
    ) {
        return mount(MessageItem, {
            props: {
                message: {
                    id: "message-actor",
                    sessionId: "session-1",
                    role: "assistant",
                    content: "answer",
                    timestamp: "2026-11-04T00:00:00Z",
                    ...message,
                },
                ...(options.responder ? { responder: options.responder } : {}),
                ...(options.showActor === undefined ? {} : { showActor: options.showActor }),
            },
            global: { plugins: [i18n, createPinia()] },
        });
    }

    it("puts an actor badge on the process row in a mixed-principal thread", () => {
        const wrapper = mountActorMessage(
            { participantId: "part-agent-alpha", marker: "status", status: "thinking" },
            { responder: participant(), showActor: true },
        );
        const badge = wrapper
            .get('[data-testid="process-thinking"]')
            .get('[data-testid="process-row-actor"]');
        expect(badge.attributes("data-actor-principal-id")).toBe("part-agent-alpha");
        expect(badge.attributes("data-actor-kind")).toBe("AGENT");
        expect(badge.text()).toContain("Agent Alpha");
        wrapper.unmount();
    });

    it("keeps process rows unlabeled in a single-principal thread (showActor=false)", () => {
        const wrapper = mountActorMessage(
            { participantId: "part-agent-alpha", marker: "status", status: "thinking" },
            { responder: participant(), showActor: false },
        );
        expect(wrapper.find('[data-testid="process-row-actor"]').exists()).toBe(false);
        // 身份行仍在（消息级身份不靠过程行徽标承担）：marker 消息没有消息体，换普通消息
        // 看同一 responder 的身份行。
        const message = mountActorMessage(
            { participantId: "part-agent-alpha" },
            { responder: participant(), showActor: false },
        );
        expect(message.find('[data-testid="message-responder"]').exists()).toBe(true);
        wrapper.unmount();
        message.unmount();
    });

    // ── PLAN-0572 / BL-555 G3（持久化 toolCalls 快照截断态） ──────────────────
    describe("MessageItem toolCalls truncation notice (BL-555 G3)", () => {
        function mountToolCallsMessage(overrides: Partial<Message> = {}) {
            return mount(MessageItem, {
                props: {
                    message: {
                        id: "message-truncated",
                        sessionId: "session-1",
                        role: "assistant",
                        content: "",
                        timestamp: "2026-11-10T00:00:00Z",
                        toolCalls: [
                            {
                                id: "tc-1",
                                name: "read_file",
                                arguments: "{}",
                                status: "completed",
                                startedAt: "2026-11-10T00:00:01.000Z",
                            },
                        ],
                        ...overrides,
                    },
                },
                global: { plugins: [i18n, createPinia()] },
            });
        }

        it("shows visible/total and keeps the persisted cards when the snapshot is truncated", () => {
            const wrapper = mountToolCallsMessage({
                toolCallsTruncated: true,
                toolCallsTotal: 250,
            });

            const notice = wrapper.get('[data-testid="tool-calls-truncation-notice"]');
            expect(notice.text()).toContain(
                i18n.global.t("chat.toolCallsTruncationNotice", { visible: 1, total: 250 }),
            );
            // 既有 toolCalls 渲染不被破坏。
            expect(wrapper.findAll('[data-testid="tool-card"]')).toHaveLength(1);
            wrapper.unmount();
        });

        it("renders no notice when the snapshot is not truncated (flag absent or false)", () => {
            const absent = mountToolCallsMessage();
            expect(absent.find('[data-testid="tool-calls-truncation-notice"]').exists()).toBe(
                false,
            );
            absent.unmount();

            const explicitFalse = mountToolCallsMessage({ toolCallsTruncated: false });
            expect(
                explicitFalse.find('[data-testid="tool-calls-truncation-notice"]').exists(),
            ).toBe(false);
            explicitFalse.unmount();
        });

        it("expands the notice to disclose that earlier calls are not persisted", async () => {
            const wrapper = mountToolCallsMessage({
                toolCallsTruncated: true,
                toolCallsTotal: 250,
                runId: "run-truncated",
            });

            const toggle = wrapper.get('[data-testid="tool-calls-truncation-toggle"]');
            expect(toggle.attributes("aria-expanded")).toBe("false");
            expect(wrapper.find('[data-testid="tool-calls-truncation-body"]').exists()).toBe(false);

            await toggle.trigger("click");

            expect(
                wrapper
                    .get('[data-testid="tool-calls-truncation-toggle"]')
                    .attributes("aria-expanded"),
            ).toBe("true");
            const body = wrapper.get('[data-testid="tool-calls-truncation-body"]');
            expect(body.text()).toContain(i18n.global.t("chat.toolCallsTruncationDetail"));
            expect(body.text()).toContain("run-truncated");
            wrapper.unmount();
        });
    });

    it("carries the actor identity on the message identity dot (DOM assertion surface)", () => {
        const wrapper = mountActorMessage(
            { participantId: "part-agent-beta" },
            {
                responder: participant({
                    participantId: "part-agent-beta",
                    principalId: "agent-beta",
                    displayName: "Agent Beta",
                }),
            },
        );
        const dot = wrapper.get('[data-testid="message-responder-initials"]');
        expect(dot.attributes("data-actor-principal-id")).toBe("part-agent-beta");
        expect(dot.attributes("data-actor-kind")).toBe("AGENT");
        // D-1142 ①：缩写恰好 1 个字符 ⇒ "Agent Beta" 是 "A"，不是 "AB"。
        expect(dot.text()).toBe("A");
        wrapper.unmount();
    });

    it("renders no actor anywhere without server attribution (never back-fills a responder)", () => {
        const wrapper = mountActorMessage(
            { participantId: undefined, marker: "status", status: "thinking" },
            { showActor: true },
        );
        expect(wrapper.find('[data-testid="process-row-actor"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="message-responder"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("passes the same actor down to tool cards", () => {
        const wrapper = mountActorMessage(
            {
                participantId: "part-agent-alpha",
                toolCalls: [
                    {
                        id: "tc-1",
                        name: "read_file",
                        arguments: "{}",
                        status: "completed",
                        startedAt: "2026-11-04T00:00:01.000Z",
                    },
                ],
            },
            { responder: participant(), showActor: true },
        );
        const badge = wrapper
            .get('[data-testid="tool-card"]')
            .get('[data-testid="process-row-actor"]');
        expect(badge.attributes("data-actor-principal-id")).toBe("part-agent-alpha");
        wrapper.unmount();
    });
});

// ── PLAN-0659 T1.3 (投递语义) ───────────────────────────────────────────────
describe("MessageItem delivery header (PLAN-0659 T1.3)", () => {
    function mountDelivery(message: Partial<Message>, delivery?: ResolvedDelivery) {
        return mount(MessageItem, {
            props: {
                message: {
                    id: "message-delivery",
                    sessionId: "session-1",
                    role: "user",
                    content: "请 @Member Two 一起看",
                    timestamp: "2026-11-04T00:00:00Z",
                    ...message,
                },
                ...(delivery ? { delivery } : {}),
            },
            global: { plugins: [i18n, createPinia()] },
        });
    }

    it("renders 发送 / 抄送 / 被@ 三态: @ highlighted as its own chip", () => {
        const wrapper = mountDelivery(
            {},
            { to: ["Owner One"], mentions: ["Member Two"], cc: ["Viewer Three"], unresolved: [] },
        );

        const header = wrapper.get('[data-testid="message-delivery"]');
        expect(header.text()).toContain(i18n.global.t("chat.delivery.to", { name: "Owner One" }));
        expect(header.text()).toContain(
            i18n.global.t("chat.delivery.cc", { names: "Viewer Three" }),
        );
        const mention = wrapper.get('[data-testid="message-delivery-mention"]');
        expect(mention.text()).toBe("@Member Two");
        expect(mention.attributes("title")).toBe(
            i18n.global.t("chat.delivery.mentioned", { name: "Member Two" }),
        );
        // 单引用的 @ 不再重复进抄送名单（去重在三态解析里做）。
        expect(header.text()).not.toContain("Member Two,");
        wrapper.unmount();
    });

    it("renders mention-only delivery (history messages after BL-239 loses TO/CC)", () => {
        const wrapper = mountDelivery(
            {},
            { to: [], mentions: ["Member Two"], cc: [], unresolved: [] },
        );
        expect(wrapper.find('[data-testid="message-delivery-to"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="message-delivery-cc"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="message-delivery-cc-none"]').text()).toBe(
            i18n.global.t("chat.delivery.ccNone"),
        );
        expect(wrapper.findAll('[data-testid="message-delivery-cc-none"]')).toHaveLength(1);
        expect(wrapper.get('[data-testid="message-delivery-mention"]').text()).toBe("@Member Two");
        wrapper.unmount();
    });

    it("shows 无抄送 on a TO-only send instead of an empty chip", () => {
        const wrapper = mountDelivery(
            {},
            { to: ["Owner One"], mentions: [], cc: [], unresolved: [] },
        );
        expect(wrapper.get('[data-testid="message-delivery-to"]').text()).toContain("Owner One");
        expect(wrapper.find('[data-testid="message-delivery-cc"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="message-delivery-cc-none"]').text()).toBe("无抄送");
        wrapper.unmount();
    });

    it("renders a multi-target TO set as one joined 发送 line (PLAN-0665 M2)", () => {
        const wrapper = mountDelivery(
            {},
            {
                to: ["Owner One", "Agent Alpha"],
                mentions: [],
                cc: [],
                unresolved: [],
            },
        );
        const header = wrapper.get('[data-testid="message-delivery"]');
        expect(header.text()).toContain(
            i18n.global.t("chat.delivery.to", { name: "Owner One、Agent Alpha" }),
        );
        wrapper.unmount();
    });

    it("renders no delivery header when there is nothing to show", () => {
        const wrapper = mountDelivery({});
        expect(wrapper.find('[data-testid="message-delivery"]').exists()).toBe(false);
        wrapper.unmount();
    });

    /**
     * task-66①（D-1884-B）正向钉：花名册解析不掉的原文 token 必须上屏。真栈反例锚点是
     * `@ewLeadXYZ`——LEAD 的气泡说「我已经把下一步交给你」，而没有任何地方说这个名字没送到。
     */
    it("shows the unresolved @token verbatim on the message that carries it", () => {
        const wrapper = mountDelivery(
            { role: "assistant", content: "@ewLeadXYZ 我已经把下一步交给你" },
            { to: [], mentions: [], cc: [], unresolved: ["@ewLeadXYZ"] },
        );
        const chip = wrapper.get('[data-testid="message-delivery-unresolved"]');
        expect(chip.text()).toBe(
            i18n.global.t("chat.delivery.unresolved", { names: "@ewLeadXYZ" }),
        );
        expect(chip.text()).toContain("@ewLeadXYZ");
        // task-66① 追加：title = 那句人话解释 + 全文（两段都要在，别把解释换成纯文本）
        expect(chip.attributes("title")).toContain(i18n.global.t("chat.delivery.unresolvedHint"));
        expect(chip.attributes("title")).toContain("@ewLeadXYZ");
        // 反向钉：未识别不是「被 @」，不得冒充成功送达的样式
        expect(wrapper.find('[data-testid="message-delivery-mention"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("renders the unresolved marker together with a real TO (partial delivery is not all-or-nothing)", () => {
        const wrapper = mountDelivery(
            {},
            { to: ["Owner One"], mentions: [], cc: [], unresolved: ["@ghost"] },
        );
        expect(wrapper.find('[data-testid="message-delivery-to"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="message-delivery-unresolved"]').text()).toContain(
            "@ghost",
        );
        wrapper.unmount();
    });

    /**
     * task-66① 追加（Lead 2026-11-19 批准「chip 显示截断 + title 全文」）。
     *
     * <p>为什么需要：{@code MentionParser} 的 token 边界是空白/标点，模型没打空格时**整串中文**
     * 就是一个 token（真栈实测 {@code @ewLeadXYZ我已经把下一步交给你}）——逐字渲染会把投递行撑成
     * 一大段。两侧一起钉：可见文本截断（有省略号、比原文短），title 仍给**全文**（截断只在显示层，
     * 数据 verbatim 不变）。</p>
     */
    it("truncates a very long unresolved token for display but keeps the full text in the title", () => {
        const longToken = "@ewLeadXYZ我已经把下一步交给你了请查收并在今天下班前回复我谢谢配合";
        const wrapper = mountDelivery(
            { role: "assistant", content: longToken },
            { to: [], mentions: [], cc: [], unresolved: [longToken] },
        );
        const chip = wrapper.get('[data-testid="message-delivery-unresolved"]');
        expect(chip.text().length).toBeLessThan(longToken.length + 8);
        expect(chip.text()).toContain("…");
        expect(chip.text()).not.toContain(longToken);
        expect(chip.attributes("title")).toContain(longToken);
        wrapper.unmount();
    });

    /**
     * task-21：agent 回复里的代码块含 `@click="toTop"` 时，CP 的 `MentionParser` 不再把它投影成
     * `unresolved` ⇒ 消息上不得出现「未识别」chip。UI 侧不自行解析正文里的 `@`（实现不动，
     * `deliveryView.ts` 只对 user 重建 @）：chip 的唯一来源是 wire 的 `unresolved`。
     */
    it("shows no unresolved marker for an agent reply whose code block contains @click", () => {
        const wrapper = mountDelivery({
            role: "assistant",
            content: '示例：\n```vue\n<button @click="toTop">top</button>\n```\n以上。',
        });
        expect(wrapper.find('[data-testid="message-delivery-unresolved"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="message-delivery"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("renders no unresolved marker for a clean audience", () => {
        const wrapper = mountDelivery(
            {},
            { to: ["Owner One"], mentions: [], cc: [], unresolved: [] },
        );
        expect(wrapper.find('[data-testid="message-delivery-unresolved"]').exists()).toBe(false);
        wrapper.unmount();
    });
});

describe("MessageItem attachment preview (PLAN-0683)", () => {
    function attachmentMessage(size: number) {
        return {
            id: "message-attachment",
            sessionId: "session-1",
            role: "user" as const,
            content: "",
            timestamp: "2026-09-29T00:00:00Z",
            attachments: [
                {
                    id: "att-1",
                    name: "notes.txt",
                    type: "text/plain",
                    size,
                    url: "/api/v1/files/att-1",
                    state: "done" as const,
                },
            ],
        };
    }

    it("formats a 33-byte attachment as bytes, not 0.0 KB", () => {
        const wrapper = mount(MessageItem, {
            props: { message: attachmentMessage(33) },
            global: { plugins: [i18n, createPinia()] },
        });
        expect(wrapper.get('[data-testid="message-attachment"]').text()).toContain("33 B");
        wrapper.unmount();
    });

    it("formats a kilobyte-scale attachment with one decimal KB", () => {
        const wrapper = mount(MessageItem, {
            props: { message: attachmentMessage(12 * 1024) },
            global: { plugins: [i18n, createPinia()] },
        });
        expect(wrapper.get('[data-testid="message-attachment"]').text()).toContain("12.0 KB");
        wrapper.unmount();
    });

    it.each(["zh-Hans", "en"] as const)(
        "names attachment download and message delete actions (%s)",
        (locale) => {
            const previous = i18n.global.locale.value;
            i18n.global.locale.value = locale;
            try {
                const wrapper = mount(MessageItem, {
                    props: { message: attachmentMessage(33) },
                    global: { plugins: [i18n, createPinia()] },
                });

                const download = wrapper.get('[data-testid="message-attachment-download"]');
                expect(download.attributes("aria-label")).toBe(
                    i18n.global.t("files.downloadNamed", { name: "notes.txt" }),
                );
                expect(download.get("svg").attributes("aria-hidden")).toBe("true");

                const remove = wrapper.get('[data-testid="message-delete-button"]');
                expect(remove.attributes("aria-label")).toBe(i18n.global.t("chat.deleteMessage"));
                expect(remove.get("svg").attributes("aria-hidden")).toBe("true");
                wrapper.unmount();
            } finally {
                i18n.global.locale.value = previous;
            }
        },
    );

    function messageWithAttachment(): Message {
        return {
            id: "message-attachment",
            sessionId: "session-1",
            role: "user",
            content: "see attached",
            timestamp: "2026-11-07T00:00:00Z",
            attachments: [
                {
                    id: "att-1",
                    name: "range-206-screenshot.png",
                    type: "image/png",
                    size: 12.4 * 1024 * 1024,
                    url: "/api/v1/files/att-1",
                    state: "done",
                },
            ],
        };
    }

    it("keeps the thumbnail lazy and opens the budgeted preview from the card", async () => {
        const wrapper = mount(MessageItem, {
            props: { message: messageWithAttachment() },
            global: { plugins: [i18n, createPinia()] },
        });

        const image = wrapper.get("img");
        expect(image.attributes("loading")).toBe("lazy");
        expect(image.attributes("decoding")).toBe("async");
        expect(wrapper.find('[data-testid="attachment-preview-dialog"]').exists()).toBe(false);

        await wrapper.get('[data-testid="message-attachment-preview-trigger"]').trigger("click");

        expect(wrapper.find('[data-testid="attachment-preview-dialog"]').exists()).toBe(true);
        wrapper.unmount();
    });
});

describe("MessageItem Agent principal binding refusal (PLAN-0750 / G8 task-155)", () => {
    function mountErrorMessage(code: string) {
        return mount(MessageItem, {
            props: {
                message: {
                    id: `message-${code}`,
                    sessionId: "session-1",
                    role: "assistant",
                    content: "",
                    timestamp: "2026-11-10T00:00:00Z",
                    runId: "run-refused",
                    runStatus: "failed",
                    terminalOutcome: "error",
                    errorCode: code,
                    error: "An active Agent principal bound to this Workspace is required",
                    retryable: false,
                },
            },
            global: { plugins: [i18n, createPinia()] },
        });
    }

    // Positive: the dedicated code branches to actionable binding guidance, not a bare 403.
    it("renders binding guidance for AGENT_PRINCIPAL_MISSING", async () => {
        const wrapper = mountErrorMessage("AGENT_PRINCIPAL_MISSING");

        const error = wrapper.get('[data-testid="message-error"]');
        expect(error.text()).toContain(i18n.global.t("errors.recoveryAgentPrincipalMissing"));
        expect(error.text()).not.toContain("AGENT_PRINCIPAL_MISSING");
        expect(wrapper.get('[data-testid="message-error-recovery-action-repair"]').text()).toBe(
            i18n.global.t("errors.recoveryAgentAction"),
        );
        expect(wrapper.get('[data-testid="message-error-recovery-alternative"]').text()).toContain(
            "工作区管理员",
        );
        // The CP's raw English detail must not reach the visible surface (DEV-011).
        expect(error.text()).not.toContain("An active Agent principal bound to this Workspace");
        await wrapper.get('[data-testid="message-error-recovery-detail-toggle"]').trigger("click");
        await nextTick();
        expect(wrapper.get('[data-testid="message-error-recovery-code"]').text()).toBe(
            "AGENT_PRINCIPAL_MISSING",
        );
        wrapper.unmount();
    });

    // Negative: any other 403-style code still takes the generic mapped line, not the guidance.
    it("keeps the generic copy for other 403 codes", () => {
        const wrapper = mountErrorMessage("FORBIDDEN");

        const error = wrapper.get('[data-testid="message-error"]');
        expect(wrapper.find('[data-testid="message-error-recovery"]').exists()).toBe(false);
        expect(error.text()).toContain("FORBIDDEN");
        expect(error.text()).not.toContain(i18n.global.t("chat.principalMissing"));
        wrapper.unmount();
    });
});

describe("MessageItem tool process timeline", () => {
    it("renders ordered process rows before the final answer with step identity", () => {
        const wrapper = mount(MessageItem, {
            props: {
                message: {
                    id: "message-process",
                    sessionId: "session-1",
                    role: "assistant",
                    content: "final answer",
                    timestamp: "2026-12-10T01:00:10.000Z",
                    parts: [
                        { type: "reasoning", content: "inspect the workspace first" },
                        { type: "text", content: "final answer" },
                    ],
                    toolCalls: [
                        {
                            id: "tc-1",
                            name: "custom_read_a",
                            arguments: "{}",
                            status: "completed",
                            startedAt: "2026-12-10T01:00:00.000Z",
                            completedAt: "2026-12-10T01:00:03.000Z",
                        },
                        {
                            id: "tc-2",
                            name: "custom_read_b",
                            arguments: "{}",
                            status: "running",
                            startedAt: "2026-12-10T01:00:01.000Z",
                        },
                    ],
                },
            },
            global: { plugins: [i18n, createPinia()] },
        });

        const timeline = wrapper.get('[data-testid="message-process-timeline"]');
        const bubble = wrapper.get('[data-slot="bubble"]');
        expect(
            timeline.element.compareDocumentPosition(bubble.element) &
                Node.DOCUMENT_POSITION_FOLLOWING,
        ).toBeTruthy();
        expect(timeline.text()).toContain("inspect the workspace first");
        expect(
            wrapper.findAll('[data-testid="process-row-step"]').map((step) => step.text()),
        ).toEqual(["#1", "#2"]);
        expect(wrapper.get('[data-testid="tool-step-group-header"]').text()).toContain("×2");
        wrapper.unmount();
    });
});
