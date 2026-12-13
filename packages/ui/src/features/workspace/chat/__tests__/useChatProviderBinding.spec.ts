import { beforeEach, describe, expect, it, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import { defineComponent, h, ref } from "vue";
import { mount } from "@vue/test-utils";
import { api, ApiError } from "../../../../composables/api";
import { i18n } from "../../../../i18n";
import { useConfigStore } from "../../../../stores/config";
import type { SessionParticipantView } from "../../../../types/participant";
import type { ProviderConnection } from "../../../../types/providerConnection";
import { useChatStore } from "../stores/chat";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { useChatProviderBinding } from "../composables/useChatProviderBinding";
import type { ChatSendPayload } from "../composables/useChatSend";

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message: string) => void>(),
        error: vi.fn<(message: string) => void>(),
        warning: vi.fn<(message: string) => void>(),
        info: vi.fn<(message: string) => void>(),
    },
}));

const SESSION_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const PARTICIPANT_ID = "participant-agent";
const PRINCIPAL_ID = "agent-principal";

function participant(overrides: Partial<SessionParticipantView> = {}): SessionParticipantView {
    return {
        participantId: PARTICIPANT_ID,
        principalKind: "AGENT",
        principalId: PRINCIPAL_ID,
        displayName: "Agent One",
        role: "MEMBER",
        deliveryDefaults: ["to"],
        orderIndex: 10,
        wakePolicy: "ALL_MESSAGES",
        respondPolicy: "ALWAYS",
        disabledAt: null,
        defaultModelProvider: null,
        defaultModelName: null,
        ...overrides,
    };
}

function connection(overrides: Partial<ProviderConnection> = {}): ProviderConnection {
    return {
        id: "connection-deepseek-default",
        providerId: "deepseek",
        connectionKey: "default",
        apiTypeId: "openai-chat",
        apiTypeVersion: 1,
        operation: "chat",
        label: "DeepSeek default",
        scope: "USER",
        modelDiscovery: "curated",
        manualModels: [],
        hasKey: true,
        enabled: true,
        status: "READY",
        revision: 1,
        ...overrides,
    };
}

function testRouter() {
    return createRouter({
        history: createMemoryHistory(),
        routes: [{ path: "/:pathMatch(.*)*", component: { template: "<div />" } }],
    });
}

function mountBinding() {
    let binding!: ReturnType<typeof useChatProviderBinding>;
    const send = vi.fn<(payload: ChatSendPayload) => Promise<void>>(async () => undefined);
    const Host = defineComponent({
        setup() {
            binding = useChatProviderBinding({
                sessionId: () => SESSION_ID,
                inputComponent: ref(null),
                send,
            });
            return () => h("div");
        },
    });
    const wrapper = mount(Host, {
        global: { plugins: [i18n, testRouter()] },
    });
    return { wrapper, binding, send };
}

beforeEach(() => {
    setActivePinia(createPinia());
    const participants = useSessionParticipantsStore();
    participants.sessionId = SESSION_ID;
    participants.participants = [participant()];

    const config = useConfigStore();
    config.mergedConfig["model-config"] = {
        profile: JSON.stringify({
            providerId: "deepseek",
            connectionKey: "default",
            model: "deepseek-flash",
        }),
    };
    vi.spyOn(config, "loadProviderConnections").mockResolvedValue();
    vi.spyOn(api, "updateAgentPrincipal").mockResolvedValue({
        defaultModelProvider: "deepseek",
        defaultModelName: "deepseek-flash",
    } as never);
});

describe("useChatProviderBinding · auto-bind", () => {
    it("offers auto-bind only when the profile resolves to one enabled READY chat connection", async () => {
        const config = useConfigStore();
        config.providerConnections = [connection()];
        const { wrapper, binding } = mountBinding();

        await expect(binding.guardProviderBinding(SESSION_ID, [PARTICIPANT_ID])).resolves.toBe(
            true,
        );

        expect(api.updateAgentPrincipal).toHaveBeenCalledWith(PRINCIPAL_ID, {
            defaultModelProvider: "deepseek",
            defaultModelName: "deepseek-flash",
        });
        expect(binding.providerBindingGuide.value).toBeNull();
        wrapper.unmount();
    });

    it("does not offer auto-bind when the profile has no enabled READY chat connection", async () => {
        const config = useConfigStore();
        config.providerConnections = [
            connection({ status: "UNVERIFIED" }),
            connection({ id: "connection-embedding", operation: "embedding" }),
        ];
        const { wrapper, binding } = mountBinding();

        await expect(binding.guardProviderBinding(SESSION_ID, [PARTICIPANT_ID])).resolves.toBe(
            false,
        );

        expect(api.updateAgentPrincipal).not.toHaveBeenCalled();
        expect(binding.providerBindingGuide.value).toMatchObject({
            agentName: "Agent One",
            canAutoBind: false,
        });
        wrapper.unmount();
    });

    it("treats a filled Agent default as ready only when its chat connection is READY", async () => {
        const participants = useSessionParticipantsStore();
        participants.participants = [
            participant({
                defaultModelProvider: "deepseek",
                defaultModelName: "deepseek-flash",
            }),
        ];
        const config = useConfigStore();
        config.providerConnections = [connection({ status: "UNVERIFIED" })];
        const { wrapper, binding } = mountBinding();

        await expect(binding.guardProviderBinding(SESSION_ID, [PARTICIPANT_ID])).resolves.toBe(
            false,
        );

        expect(api.updateAgentPrincipal).not.toHaveBeenCalled();
        expect(binding.providerBindingGuide.value).toMatchObject({
            agentName: "Agent One",
            canAutoBind: false,
        });

        config.providerConnections = [connection({ enabled: false, status: "READY" })];
        await expect(binding.guardProviderBinding(SESSION_ID, [PARTICIPANT_ID])).resolves.toBe(
            false,
        );

        config.providerConnections = [connection()];
        await expect(binding.guardProviderBinding(SESSION_ID, [PARTICIPANT_ID])).resolves.toBe(
            true,
        );
        wrapper.unmount();
    });

    it("fails open when the connection roster cannot be loaded", async () => {
        const participants = useSessionParticipantsStore();
        participants.participants = [
            participant({
                defaultModelProvider: "deepseek",
                defaultModelName: "deepseek-flash",
            }),
        ];
        const config = useConfigStore();
        vi.mocked(config.loadProviderConnections).mockRejectedValueOnce(
            new Error("connection roster unavailable"),
        );
        const { wrapper, binding } = mountBinding();

        await expect(binding.guardProviderBinding(SESSION_ID, [PARTICIPANT_ID])).resolves.toBe(
            true,
        );

        expect(api.updateAgentPrincipal).not.toHaveBeenCalled();
        expect(binding.providerBindingGuide.value).toBeNull();
        wrapper.unmount();
    });

    it("fails open when the Agent provider is absent from visible connections", async () => {
        const participants = useSessionParticipantsStore();
        participants.participants = [
            participant({
                defaultModelProvider: "deepseek",
                defaultModelName: "deepseek-flash",
            }),
        ];
        const config = useConfigStore();
        config.providerConnections = [
            connection({
                id: "connection-openai-default",
                providerId: "openai",
                connectionKey: "default",
            }),
        ];
        const { wrapper, binding } = mountBinding();

        await expect(binding.guardProviderBinding(SESSION_ID, [PARTICIPANT_ID])).resolves.toBe(
            true,
        );

        expect(api.updateAgentPrincipal).not.toHaveBeenCalled();
        expect(binding.providerBindingGuide.value).toBeNull();
        wrapper.unmount();
    });

    it("does not offer auto-bind when multiple same-key connections are usable", async () => {
        const config = useConfigStore();
        config.providerConnections = [
            connection(),
            connection({ id: "connection-deepseek-default-2" }),
        ];
        const { wrapper, binding } = mountBinding();

        await expect(binding.guardProviderBinding(SESSION_ID, [PARTICIPANT_ID])).resolves.toBe(
            false,
        );

        expect(api.updateAgentPrincipal).not.toHaveBeenCalled();
        expect(binding.providerBindingGuide.value).toMatchObject({
            agentName: "Agent One",
            canAutoBind: false,
        });
        wrapper.unmount();
    });

    it("checks the first Agent in TO order, matching CP's Run owner", async () => {
        const participants = useSessionParticipantsStore();
        participants.participants = [
            participant({ role: "MEMBER" }),
            participant({
                participantId: "participant-agent-2",
                principalId: "agent-principal-2",
                displayName: "Agent Two",
                role: "MEMBER",
                deliveryDefaults: ["to"],
            }),
        ];
        const config = useConfigStore();
        config.providerConnections = [connection()];
        const { wrapper, binding } = mountBinding();

        await expect(
            binding.guardProviderBinding(SESSION_ID, [PARTICIPANT_ID, "participant-agent-2"]),
        ).resolves.toBe(true);

        expect(api.updateAgentPrincipal).toHaveBeenCalledWith(PRINCIPAL_ID, {
            defaultModelProvider: "deepseek",
            defaultModelName: "deepseek-flash",
        });
        wrapper.unmount();
    });

    it("keeps the original message pending until a transient repair failure succeeds", async () => {
        const config = useConfigStore();
        config.providerConnections = [connection()];
        vi.mocked(api.updateAgentPrincipal)
            .mockRejectedValueOnce(
                new ApiError({
                    status: 503,
                    code: "SERVICE_UNAVAILABLE",
                    detail: "try again",
                    requestId: "req-1741-retry",
                }),
            )
            .mockResolvedValueOnce({
                defaultModelProvider: "deepseek",
                defaultModelName: "deepseek-flash",
            } as never);
        const { wrapper, binding, send } = mountBinding();
        const pending: ChatSendPayload = {
            content: "original message",
            cc: ["cc-1"],
            toParticipantIds: [PARTICIPANT_ID],
        };
        binding.pendingProviderBindingSend.value = pending;

        await expect(binding.retryProviderBindingGuide()).resolves.toBeUndefined();
        expect(binding.pendingProviderBindingSend.value).toStrictEqual(pending);
        expect(send).not.toHaveBeenCalled();
        expect(binding.providerBindingGuide.value).toMatchObject({ canAutoBind: true });

        await expect(binding.retryProviderBindingGuide()).resolves.toBeUndefined();
        expect(binding.pendingProviderBindingSend.value).toBeNull();
        expect(send).toHaveBeenCalledWith(pending);
        wrapper.unmount();
    });

    it("repairs from a failed message and replays its original content and delivery", async () => {
        const config = useConfigStore();
        config.providerConnections = [connection()];
        const { wrapper, binding, send } = mountBinding();

        await expect(
            binding.repairProviderForRequest({
                prompt: "original question",
                cc: ["cc-1"],
                toParticipantIds: [PARTICIPANT_ID],
                branchId: "branch-1",
            }),
        ).resolves.toBe(true);

        expect(send).toHaveBeenCalledWith({
            content: "original question",
            attachments: undefined,
            branchIdOverride: "branch-1",
            speakAsParticipantId: undefined,
            cc: ["cc-1"],
            toParticipantIds: [PARTICIPANT_ID],
        });
        expect(binding.pendingProviderBindingSend.value).toBeNull();
        wrapper.unmount();
    });

    it("keeps the failed message ready when no auto-bind candidate exists", async () => {
        const config = useConfigStore();
        config.providerConnections = [];
        const { wrapper, binding, send } = mountBinding();

        await expect(
            binding.repairProviderForRequest({
                prompt: "original question",
                toParticipantIds: [PARTICIPANT_ID],
            }),
        ).resolves.toBe(false);

        expect(send).not.toHaveBeenCalled();
        expect(binding.pendingProviderBindingSend.value?.content).toBe("original question");
        expect(binding.providerBindingGuide.value).toMatchObject({ canAutoBind: false });
        wrapper.unmount();
    });

    it("stores the pending question before leaving for model settings", async () => {
        const { wrapper, binding } = mountBinding();
        binding.pendingProviderBindingSend.value = { content: "original question" };

        await binding.openProviderSettings();

        expect(useChatStore().getDraft(SESSION_ID)).toBe("original question");
        expect(binding.pendingProviderBindingSend.value).toBeNull();
        wrapper.unmount();
    });
});
