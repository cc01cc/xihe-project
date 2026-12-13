import { beforeEach, describe, expect, it, vi } from "vitest";
import { defineComponent, h, ref, type Ref } from "vue";
import { mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../../i18n";
import type { Message } from "../../../../types";
import type { SessionParticipantView } from "../../../../types/participant";
import {
    MESSAGE_ONLY_NO_RECIPIENT_RECEIPT,
    useChatSend,
    type MessageWithSendReceipt,
} from "../composables/useChatSend";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { useChatStore } from "../stores/chat";
import { api as apiClient } from "../../../../composables/api";

const SESSION_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const BRANCH_ID = "44444444-4444-4444-8444-444444444444";

type GuardProviderBinding = (
    sessionId: string,
    toParticipantIds?: string[],
    speakAsParticipantId?: string,
) => Promise<boolean>;

type SendMessage = (...args: unknown[]) => Promise<{
    runId?: string;
    runIds?: string[];
    messageId: string;
    status: Message["runStatus"];
    notifiedTargets?: Array<{ participantId: string }>;
    failedTargets?: Array<{ participantId: string }>;
    deferredTargets?: Array<{ participantId: string }>;
    suppressedTargets?: Array<{ participantId: string }>;
}>;

function participant(
    participantId: string,
    principalKind: "HUMAN" | "AGENT",
): SessionParticipantView {
    return {
        participantId,
        principalKind,
        principalId: `${participantId}-principal`,
        displayName: participantId,
        role: "MEMBER",
        deliveryDefaults: principalKind === "AGENT" ? ["to"] : null,
        orderIndex: 10,
        wakePolicy: "ALL_MESSAGES",
        respondPolicy: "ALWAYS",
        disabledAt: null,
    };
}

function mountHarness(
    guardProviderBinding: GuardProviderBinding,
    messages: Ref<Message[]> = ref([
        {
            id: "earlier",
            sessionId: SESSION_ID,
            role: "user",
            content: "earlier",
            timestamp: "2026-12-02T00:00:00Z",
        } as Message,
    ]),
) {
    const sendMessage = vi.fn<SendMessage>(async () => ({
        runId: "run-1",
        messageId: "message-1",
        status: "thinking" as Message["runStatus"],
    }));
    let api!: ReturnType<typeof useChatSend>;

    const Host = defineComponent({
        setup() {
            api = useChatSend({
                sessionId: () => SESSION_ID,
                isStreaming: () => false,
                selectedBranchId: ref(BRANCH_ID),
                messages,
                route: { params: {}, path: "/workspace/ws/session/s" },
                inputComponent: ref({ clearDraft: () => undefined }),
                streamComponent: ref({ sendMessage }),
                pendingProviderBindingSend: ref(null),
                guardProviderBinding,
                isSteerMode: () => false,
                steer: vi.fn<(...args: unknown[]) => Promise<void>>(async () => undefined),
            });
            return () => h("div");
        },
    });

    const wrapper = mount(Host, { global: { plugins: [i18n] } });
    return { wrapper, api, sendMessage };
}

beforeEach(() => {
    vi.restoreAllMocks();
    setActivePinia(createPinia());
    const participants = useSessionParticipantsStore();
    participants.sessionId = SESSION_ID;
    participants.participants = [participant("human-1", "HUMAN"), participant("agent-1", "AGENT")];
});

function mountReceiptHarness(
    result: Awaited<ReturnType<SendMessage>>,
    guardProviderBinding: GuardProviderBinding = async () => true,
) {
    vi.spyOn(apiClient, "getMessages").mockResolvedValue([] as never);
    const sendMessage = vi.fn<SendMessage>(async () => result);
    let sendApi!: ReturnType<typeof useChatSend>;

    const Host = defineComponent({
        setup() {
            sendApi = useChatSend({
                sessionId: () => SESSION_ID,
                isStreaming: () => false,
                selectedBranchId: ref(BRANCH_ID),
                messages: ref([
                    {
                        id: "earlier",
                        sessionId: SESSION_ID,
                        role: "user",
                        content: "earlier",
                        timestamp: "2026-12-02T00:00:00Z",
                    } as Message,
                ]),
                route: { params: {}, path: "/workspace/ws/session/s" },
                inputComponent: ref({ clearDraft: () => undefined }),
                streamComponent: ref({ sendMessage }),
                pendingProviderBindingSend: ref(null),
                guardProviderBinding,
                isSteerMode: () => false,
                steer: vi.fn<(...args: unknown[]) => Promise<void>>(async () => undefined),
            });
            return () => h("div");
        },
    });

    const wrapper = mount(Host, { global: { plugins: [i18n] } });
    return { wrapper, sendApi, sendMessage };
}

function receiptOf(messageId: string) {
    const message = useChatStore()
        .getMessages(SESSION_ID)
        .find((row) => row.id === messageId);
    return (message as MessageWithSendReceipt | undefined)?.sendReceipt;
}

describe("useChatSend · Agent-Run guard", () => {
    it("sends a no-TO/CC message without checking any model binding", async () => {
        const guard = vi.fn<GuardProviderBinding>(async () => false);
        const { wrapper, api, sendMessage } = mountHarness(guard);

        await api.onInputSend({ content: "plain message" });

        expect(guard).not.toHaveBeenCalled();
        expect(sendMessage).toHaveBeenCalledWith(
            "plain message",
            expect.objectContaining({ toParticipantIds: undefined }),
        );
        wrapper.unmount();
    });

    it("does not guard a human-only TO notification", async () => {
        const guard = vi.fn<GuardProviderBinding>(async () => false);
        const { wrapper, api, sendMessage } = mountHarness(guard);

        await api.onInputSend({ content: "notify human", toParticipantIds: ["human-1"] });

        expect(guard).not.toHaveBeenCalled();
        expect(sendMessage).toHaveBeenCalledTimes(1);
        wrapper.unmount();
    });

    it("fails closed before /chat when an addressed Agent has no model configuration", async () => {
        const guard = vi.fn<GuardProviderBinding>(async () => false);
        const { wrapper, api, sendMessage } = mountHarness(guard);

        await api.onInputSend({ content: "run agent", toParticipantIds: ["agent-1"] });

        expect(guard).toHaveBeenCalledWith(SESSION_ID, ["agent-1"], undefined);
        expect(sendMessage).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("submits the original message after the addressed Agent's default is completed", async () => {
        const guard = vi.fn<GuardProviderBinding>(async () => true);
        const { wrapper, api, sendMessage } = mountHarness(guard);

        await api.onInputSend({
            content: "run agent",
            cc: ["cc-1"],
            toParticipantIds: ["agent-1"],
        });

        expect(guard).toHaveBeenCalledWith(SESSION_ID, ["agent-1"], undefined);
        expect(sendMessage).toHaveBeenCalledWith(
            "run agent",
            expect.objectContaining({ toParticipantIds: ["agent-1"], cc: ["cc-1"] }),
        );
        wrapper.unmount();
    });

    it("retries with the original TO/CC instead of downgrading to a plain message", async () => {
        const guard = vi.fn<GuardProviderBinding>(async () => true);
        const failed: Message = {
            id: "failed-message",
            sessionId: SESSION_ID,
            role: "user",
            content: "run agent again",
            timestamp: "2026-12-02T00:00:00Z",
            branchId: BRANCH_ID,
            delivery: { to: ["agent-1"], cc: ["cc-1"] },
        };
        const { wrapper, api, sendMessage } = mountHarness(guard, ref([failed]));

        await api.retryFailedSend("failed-message");

        expect(guard).toHaveBeenCalledWith(SESSION_ID, ["agent-1"], undefined);
        expect(sendMessage).toHaveBeenCalledWith(
            "run agent again",
            expect.objectContaining({ toParticipantIds: ["agent-1"], cc: ["cc-1"] }),
        );
        wrapper.unmount();
    });
});

describe("useChatSend · message-only receipt", () => {
    it("marks a message-only send with no explicit recipient", async () => {
        const { wrapper, sendApi } = mountReceiptHarness({
            messageId: "message-no-recipient",
            status: "succeeded",
        });

        await sendApi.onInputSend({ content: "plain message" });

        expect(receiptOf("message-no-recipient")?.kind).toBe(MESSAGE_ONLY_NO_RECIPIENT_RECEIPT);
        wrapper.unmount();
    });

    it("restores the receipt on a later history read from the durable no-run/no-delivery fact", async () => {
        const { useChatMessages } = await import("../composables/useChatMessages");
        let history!: ReturnType<typeof useChatMessages>;
        const Host = defineComponent({
            setup() {
                history = useChatMessages({
                    sessionId: () => SESSION_ID,
                    waitingOnByToolCallId: () => ({}),
                    getDerivedState: () => null,
                    loadWaitingOnProjection: async () => undefined,
                });
                return () => h("div");
            },
        });
        const wrapper = mount(Host, { global: { plugins: [i18n] } });

        const mapped = history.mapRawMessages([
            {
                id: "message-reload-receipt",
                sessionId: SESSION_ID,
                role: "user",
                content: "plain message",
                createdAt: "2026-12-02T00:00:00Z",
                runId: null,
                delivery: null,
            },
            {
                id: "message-ordinary",
                sessionId: SESSION_ID,
                role: "user",
                content: "ordinary",
                createdAt: "2026-12-02T00:01:00Z",
                runId: null,
                delivery: { to: [], cc: [] },
            },
            {
                id: "message-assistant",
                sessionId: SESSION_ID,
                role: "assistant",
                content: "reply",
                createdAt: "2026-12-02T00:02:00Z",
                runId: null,
                delivery: null,
            },
        ] as never);
        expect((mapped[0] as MessageWithSendReceipt).sendReceipt?.kind ?? undefined).toBe(
            MESSAGE_ONLY_NO_RECIPIENT_RECEIPT,
        );
        expect((mapped[1] as MessageWithSendReceipt).sendReceipt).toBeUndefined();
        expect((mapped[2] as MessageWithSendReceipt).sendReceipt).toBeUndefined();
        wrapper.unmount();
    });

    it("does not mark a send whose server buckets contain a recipient", async () => {
        const { wrapper, sendApi } = mountReceiptHarness({
            messageId: "message-notified",
            status: "succeeded",
            notifiedTargets: [{ participantId: "human-1" }],
        });

        await sendApi.onInputSend({ content: "notify through the server" });

        expect(receiptOf("message-notified")).toBeUndefined();
        wrapper.unmount();
    });

    it("treats @all as a mention recipient even though it never lands in CC", async () => {
        const { wrapper, sendApi } = mountReceiptHarness({
            messageId: "message-all",
            status: "succeeded",
        });

        await sendApi.onInputSend({ content: "@all standup in five minutes" });

        expect(receiptOf("message-all")).toBeUndefined();
        wrapper.unmount();
    });

    it.each([
        ["TO", undefined, undefined, ["human-1"]],
        ["CC", undefined, ["human-1"], undefined],
        ["speak-as", "agent-1", undefined, undefined],
    ] as const)(
        "does not mark an explicit %s message-only send",
        async (_label, asParticipantId, cc, toParticipantIds) => {
            const { wrapper, sendApi } = mountReceiptHarness({
                messageId: `message-${_label}`,
                status: "succeeded",
            });

            await sendApi.onInputSend({
                content: "explicit recipient",
                speakAsParticipantId: asParticipantId,
                cc: cc ? [...cc] : undefined,
                toParticipantIds: toParticipantIds ? [...toParticipantIds] : undefined,
            });

            expect(receiptOf(`message-${_label}`)).toBeUndefined();
            wrapper.unmount();
        },
    );

    it("does not invent a receipt when the parent send fails", async () => {
        vi.spyOn(apiClient, "getMessages").mockResolvedValue([] as never);
        const guard = vi.fn<GuardProviderBinding>(async () => true);
        const failed = mountHarness(guard);
        failed.sendMessage.mockImplementation(async () => null as never);
        await failed.api.onInputSend({ content: "fails before persistence" });
        expect(failed.sendMessage).toHaveBeenCalledTimes(1);
        expect(useChatStore().getMessages(SESSION_ID)).toHaveLength(0);
        failed.wrapper.unmount();
    });

    it("does not mark a send that actually admitted a run", async () => {
        const { wrapper, sendApi } = mountReceiptHarness({
            runId: "run-1",
            messageId: "message-run",
            status: "accepted",
        });

        await sendApi.onInputSend({ content: "run without explicit recipients" });

        expect(receiptOf("message-run")).toBeUndefined();
        wrapper.unmount();
    });
});
