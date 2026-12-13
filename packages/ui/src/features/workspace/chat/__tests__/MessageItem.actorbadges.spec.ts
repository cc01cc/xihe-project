import { mount } from "@vue/test-utils";
import { describe, expect, it, vi } from "vitest";
import { createPinia } from "pinia";
import { nextTick } from "vue";
import { i18n } from "../../../../i18n";
import type { Message } from "../../../../types";
import type { SessionParticipantView } from "../../../../types/participant";
import MessageItem from "../components/MessageItem.vue";
import type { ResolvedDelivery } from "../deliveryView";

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

describe("MessageItem actor badges", () => {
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

    // 持久化 toolCalls 快照截断态。
    describe("MessageItem toolCalls truncation notice", () => {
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
        // ①：缩写恰好 1 个字符 ⇒ "Agent Beta" 是 "A"，不是 "AB"。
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

describe("MessageItem delivery header", () => {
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

    it("renders mention-only delivery (history messages after loses TO/CC)", () => {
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

    it("renders a multi-target TO set as one joined 发送 line", () => {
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
     * ①（-B）正向钉：花名册解析不掉的原文 token 必须上屏。真栈反例锚点是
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
        // ① 追加：title = 那句人话解释 + 全文（两段都要在，别把解释换成纯文本）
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
     * ① 追加（Lead 2026-11-19 批准「chip 显示截断 + title 全文」）。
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
     * agent 回复里的代码块含 `@click="toTop"` 时，CP 的 `MentionParser` 不再把它投影成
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

describe("MessageItem attachment preview", () => {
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

describe("MessageItem Agent principal binding refusal", () => {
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
