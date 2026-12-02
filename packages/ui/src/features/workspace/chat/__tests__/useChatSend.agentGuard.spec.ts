import { beforeEach, describe, expect, it, vi } from "vitest";
import { defineComponent, h, ref } from "vue";
import { mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../../i18n";
import type { Message } from "../../../../types";
import type { SessionParticipantView } from "../../../../types/participant";
import { useChatSend } from "../composables/useChatSend";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";

const SESSION_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const BRANCH_ID = "44444444-4444-4444-8444-444444444444";

type GuardProviderBinding = (
    sessionId: string,
    toParticipantIds?: string[],
    speakAsParticipantId?: string,
) => Promise<boolean>;

type SendMessage = (...args: unknown[]) => Promise<{
    runId: string;
    messageId: string;
    status: Message["runStatus"];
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
        role: principalKind === "AGENT" ? "PRIMARY" : "MEMBER",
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
                toolMode: () => "none",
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
    setActivePinia(createPinia());
    const participants = useSessionParticipantsStore();
    participants.sessionId = SESSION_ID;
    participants.participants = [participant("human-1", "HUMAN"), participant("agent-1", "AGENT")];
});

describe("useChatSend · task-1741 Agent-Run guard", () => {
    it("sends a no-TO/CC message without checking any model binding", async () => {
        const guard = vi.fn<GuardProviderBinding>(async () => false);
        const { wrapper, api, sendMessage } = mountHarness(guard);

        await api.onInputSend("plain message");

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

        await api.onInputSend("notify human", undefined, undefined, undefined, ["human-1"]);

        expect(guard).not.toHaveBeenCalled();
        expect(sendMessage).toHaveBeenCalledTimes(1);
        wrapper.unmount();
    });

    it("fails closed before /chat when an addressed Agent has no model configuration", async () => {
        const guard = vi.fn<GuardProviderBinding>(async () => false);
        const { wrapper, api, sendMessage } = mountHarness(guard);

        await api.onInputSend("run agent", undefined, undefined, undefined, ["agent-1"]);

        expect(guard).toHaveBeenCalledWith(SESSION_ID, ["agent-1"], undefined);
        expect(sendMessage).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("submits the original message after the addressed Agent's default is completed", async () => {
        const guard = vi.fn<GuardProviderBinding>(async () => true);
        const { wrapper, api, sendMessage } = mountHarness(guard);

        await api.onInputSend("run agent", undefined, undefined, ["cc-1"], ["agent-1"]);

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
