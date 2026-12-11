import { beforeEach, describe, expect, it, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import { defineComponent, h, ref } from "vue";
import { mount } from "@vue/test-utils";
import { i18n } from "../../../../i18n";
import { useSessionStore } from "../../../../stores/session";
import type { Message } from "../../../../types";
import { parseComposeDeeplink } from "../composables/useComposeDeeplink";
import { useChatErrorRecovery } from "../composables/useChatErrorRecovery";

const { push } = vi.hoisted(() => ({ push: vi.fn<(...args: unknown[]) => Promise<void>>() }));

vi.mock("../../../../router", () => ({
    default: {
        currentRoute: { value: { params: { workspaceId: "workspace-1" } } },
        push,
    },
}));

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message: string) => void>(),
        error: vi.fn<(message: string) => void>(),
        warning: vi.fn<(message: string) => void>(),
        info: vi.fn<(message: string) => void>(),
    },
}));

const SESSION_ID = "session-1";

function message(overrides: Partial<Message>): Message {
    return {
        id: "message-1",
        sessionId: SESSION_ID,
        role: "user",
        content: "",
        timestamp: "2026-12-11T00:00:00Z",
        ...overrides,
    };
}

function mountRecovery(messages: Message[]) {
    const retryFailedSend = vi.fn<(messageId: string) => Promise<void>>(async () => undefined);
    const handleRetry = vi.fn<(messageId: string) => Promise<void>>(async () => undefined);
    const repairProviderForRequest = vi.fn<
        (request: {
            prompt: string;
            attachments?: Message["attachments"];
            branchId?: string;
            speakAsParticipantId?: string;
            cc?: string[];
            toParticipantIds?: string[];
        }) => Promise<boolean>
    >(async () => true);
    let recovery!: ReturnType<typeof useChatErrorRecovery>;
    const Host = defineComponent({
        setup() {
            recovery = useChatErrorRecovery({
                sessionId: () => SESSION_ID,
                messages: ref(messages),
                failedSendNotice: () => {
                    const latest = messages.reduce<Message | null>(
                        (previous, item) => (item.role === "user" ? item : previous),
                        null,
                    );
                    return latest?.runStatus === "failed" ? latest : null;
                },
                retryFailedSend,
                handleRetry,
                repairProviderForRequest,
            });
            return () => h("div");
        },
    });
    const wrapper = mount(Host, { global: { plugins: [i18n] } });
    return { wrapper, recovery, retryFailedSend, handleRetry, repairProviderForRequest };
}

beforeEach(() => {
    setActivePinia(createPinia());
    push.mockReset();
    useSessionStore().applySessionRecord({
        id: SESSION_ID,
        title: "T",
        workspaceId: "workspace-1",
        agentPrincipalId: "agent-1",
        createdAt: "2026-12-11T00:00:00Z",
        updatedAt: "2026-12-11T00:00:00Z",
    } as never);
});

describe("useChatErrorRecovery (task-2284)", () => {
    it("only retries the latest failed turn and ignores stale notice events", async () => {
        const messages = [
            message({ id: "old", runStatus: "failed", errorCode: "LLM_NOT_CONFIGURED" }),
            message({ id: "new", runStatus: "failed", errorCode: "LLM_NOT_CONFIGURED" }),
        ];
        const { wrapper, recovery, retryFailedSend } = mountRecovery(messages);
        await recovery.handleErrorRecovery({
            code: "LLM_NOT_CONFIGURED",
            messageId: "old",
            action: "retry",
        });
        recovery.handleFailedSendRecovery({
            code: "LLM_NOT_CONFIGURED",
            messageId: "old",
            action: "retry",
        });
        expect(retryFailedSend).not.toHaveBeenCalled();
        recovery.handleFailedSendRecovery({
            code: "LLM_NOT_CONFIGURED",
            messageId: "new",
            action: "retry",
        });
        await Promise.resolve();
        expect(retryFailedSend).toHaveBeenCalledExactlyOnceWith("new");
        wrapper.unmount();
    });
    it("repairs a provider error from the durable user turn, including delivery", async () => {
        const messages = [
            message({
                id: "user-1",
                content: "original question",
                delivery: { to: ["participant-agent"], cc: ["participant-cc"] },
            }),
            message({ id: "assistant-1", role: "assistant", errorCode: "PROVIDER_REQUIRED" }),
        ];
        const { wrapper, recovery, repairProviderForRequest } = mountRecovery(messages);

        await recovery.handleErrorRecovery({
            code: "PROVIDER_REQUIRED",
            messageId: "assistant-1",
            action: "repair",
        });

        expect(repairProviderForRequest).toHaveBeenCalledWith({
            prompt: "original question",
            attachments: undefined,
            branchId: undefined,
            speakAsParticipantId: undefined,
            cc: ["participant-cc"],
            toParticipantIds: ["participant-agent"],
        });
        wrapper.unmount();
    });

    it("retries the original user turn after the principal is bound", async () => {
        const messages = [
            message({ id: "user-1", content: "original question" }),
            message({ id: "assistant-1", role: "assistant" }),
        ];
        const { wrapper, recovery, handleRetry } = mountRecovery(messages);

        await recovery.handleErrorRecovery({
            code: "AGENT_PRINCIPAL_MISSING",
            messageId: "assistant-1",
            action: "retry",
        });

        expect(handleRetry).toHaveBeenCalledWith("assistant-1");
        wrapper.unmount();
    });

    it("creates a new Session and prefills the original prompt after a grant repair", async () => {
        const messages = [
            message({ id: "user-1", content: "run the guarded tool" }),
            message({ id: "assistant-1", role: "assistant" }),
        ];
        const { wrapper, recovery } = mountRecovery(messages);
        const sessionStore = useSessionStore();
        const createSession = vi
            .spyOn(sessionStore, "createSession")
            .mockResolvedValue({ id: "session-new" } as never);

        await recovery.handleErrorRecovery({
            code: "TOOL_GRANT_DENIED",
            messageId: "assistant-1",
            action: "new-session",
        });

        expect(createSession).toHaveBeenCalledWith("agent-1");
        expect(push).toHaveBeenCalledTimes(1);
        const target = push.mock.calls[0]![0] as {
            path: string;
            query: { compose: string };
        };
        expect(target.path).toBe("/workbench/workspace-1/session/session-new");
        expect(parseComposeDeeplink(target.query.compose)).toEqual({
            text: "run the guarded tool",
            sessionId: "session-new",
        });
        wrapper.unmount();
    });
});
