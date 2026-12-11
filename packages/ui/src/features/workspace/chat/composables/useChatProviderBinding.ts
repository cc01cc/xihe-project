import { ref, type Ref } from "vue";
import { useRouter } from "vue-router";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import { useConfigStore } from "../../../../stores/config";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { useChatStore } from "../stores/chat";
import { api } from "../../../../composables/api";
import { logger } from "../../../../lib/logger";
import { settingsDomainPath } from "../../../../lib/settingsIa";
import { parseLlmProfileValue } from "../../../../services/llmProviderProfile";
import type { AttachmentFile } from "../../../../types";
import type { SessionParticipantView } from "../../../../types/participant";
import {
    ensureProviderBinding,
    type AgentDefaultCandidate,
    type AgentModelInspection,
} from "./ensureProviderBinding";

/**
 * task-1741: Agent-Run model guard.
 *
 * <p>The Session is never a model-binding subject. Plain messages bypass this composable entirely;
 * an addressed Agent is checked against its own `defaultModelProvider/defaultModelName`. When that
 * intent is absent, auto-bind copies the effective model-config profile into the Agent principal —
 * never into the Session.</p>
 */
type ChatSend = (
    ...args: [
        content: string,
        attachments?: AttachmentFile[],
        branchIdOverride?: string,
        speakAsParticipantId?: string,
        cc?: string[],
        toParticipantIds?: string[],
    ]
) => Promise<void>;

function trimmed(value: string | null | undefined): string {
    return (value ?? "").trim();
}

export function useChatProviderBinding(opts: {
    sessionId: () => string;
    inputComponent: Ref<unknown>;
    send: ChatSend;
}) {
    const { t } = useI18n();
    const router = useRouter();
    const configStore = useConfigStore();
    const participantsStore = useSessionParticipantsStore();
    const chatStore = useChatStore();
    const input = opts.inputComponent as Ref<{ setDraft?: (text: string) => void } | null>;

    /** The original send is replayed verbatim after a successful Agent-default repair. */
    const pendingProviderBindingSend = ref<
        [string, AttachmentFile[]?, string?, string?, string[]?, string[]?] | null
    >(null);

    const providerBindingGuide = ref<{
        agentName: string | null;
        detail: string | null;
        canAutoBind: boolean;
    } | null>(null);

    function activeAgent(
        participants: SessionParticipantView[] | null,
        participantId: string | undefined,
    ): SessionParticipantView | null {
        if (!participants || !participantId) return null;
        return (
            participants.find(
                (item) =>
                    item.participantId === participantId &&
                    item.principalKind === "AGENT" &&
                    !item.disabledAt,
            ) ?? null
        );
    }

    /**
     * The addressed Agent is the model subject. CP assigns the submission Run to the first Agent
     * in TO order, so the UI checks that same owner. Follow-up entries without TO fall back to the
     * Session's first default-TO Agent, and an empty default TO set has no agent.
     */
    function runAgent(
        sessionId: string,
        toParticipantIds?: string[],
        speakAsParticipantId?: string,
    ): SessionParticipantView | null {
        const participants =
            participantsStore.sessionId === sessionId ? participantsStore.participants : null;
        if (!participants) return null;

        const addressedIds =
            toParticipantIds && toParticipantIds.length > 0
                ? toParticipantIds
                : speakAsParticipantId
                  ? [speakAsParticipantId]
                  : [];
        const addressed = addressedIds
            .map((participantId) => activeAgent(participants, participantId))
            .filter((item): item is SessionParticipantView => item !== null);
        if (addressed.length > 0) {
            return addressed[0]!;
        }
        return (
            participants.find(
                (item) =>
                    item.principalKind === "AGENT" &&
                    !item.disabledAt &&
                    (item.deliveryDefaults ?? []).includes("to"),
            ) ?? null
        );
    }

    async function profileCandidate(
        agent: SessionParticipantView,
    ): Promise<AgentDefaultCandidate | null> {
        const profile = parseLlmProfileValue(configStore.mergedConfig["model-config"]?.profile);
        if (!profile) return null;
        try {
            await configStore.loadProviderConnections();
        } catch {
            return null;
        }
        const readyConnections = configStore.providerConnections.filter(
            (connection) =>
                connection.providerId === profile.providerId &&
                connection.connectionKey === profile.connectionKey &&
                connection.operation === "chat" &&
                connection.enabled &&
                connection.status === "READY",
        );
        // The button must not offer an Agent default that the current connection roster cannot
        // resolve. Ambiguity also stays manual: CP must not pick between multiple same-key rows.
        if (readyConnections.length !== 1) return null;
        return {
            principalId: agent.principalId,
            agentName: agent.displayName ?? agent.principalId,
            provider: profile.providerId,
            model: profile.model,
        };
    }

    async function inspectAgentModel(
        sessionId: string,
        toParticipantIds?: string[],
        speakAsParticipantId?: string,
    ): Promise<AgentModelInspection> {
        const agent = runAgent(sessionId, toParticipantIds, speakAsParticipantId);
        if (!agent) {
            return {
                ready: false,
                issue: {
                    agentName: null,
                    detail: t("chat.providerBindingGuideUnknownAgent"),
                },
            };
        }

        const provider = trimmed(agent.defaultModelProvider);
        const model = trimmed(agent.defaultModelName);
        const agentName = agent.displayName ?? agent.principalId;
        if (provider && model) {
            try {
                await configStore.loadProviderConnections();
            } catch {
                // A transient roster read failure must not lock the composer. CP owns the precise
                // provider error; let the send through and surface its stable code instead.
                return { ready: true };
            }
            const providerConnections = configStore.providerConnections.filter(
                (connection) => connection.providerId === provider,
            );
            // Instance-shared connections may exist without appearing in the current user's list.
            // No visible source means no evidence to block on; fail open and let CP decide.
            if (providerConnections.length === 0) return { ready: true };
            const chatConnections = providerConnections.filter(
                (connection) => connection.operation === "chat",
            );
            const connectionReady = chatConnections.some(
                (connection) => connection.enabled && connection.status === "READY",
            );
            if (connectionReady) return { ready: true };
            const hasUnusableChatConnection = chatConnections.some(
                (connection) => !connection.enabled || connection.status !== "READY",
            );
            if (hasUnusableChatConnection) return { ready: false, issue: { agentName } };
            return { ready: true };
        }

        const candidate = await profileCandidate(agent);
        if (!candidate) {
            return {
                ready: false,
                issue: { agentName },
            };
        }
        return {
            ready: false,
            issue: { agentName },
            candidate,
        };
    }

    async function applyAgentDefault(candidate: AgentDefaultCandidate): Promise<void> {
        const updated = await api.updateAgentPrincipal(candidate.principalId, {
            defaultModelProvider: candidate.provider,
            defaultModelName: candidate.model,
        });
        const row = participantsStore.participants?.find(
            (item) => item.principalId === candidate.principalId,
        );
        if (row) {
            row.defaultModelProvider = updated.defaultModelProvider ?? candidate.provider;
            row.defaultModelName = updated.defaultModelName ?? candidate.model;
        }
        configStore.invalidateWorkspaceAgentDefaults();
    }

    async function guardProviderBinding(
        sessionId: string,
        toParticipantIds?: string[],
        speakAsParticipantId?: string,
    ): Promise<boolean> {
        return ensureProviderBinding({
            inspect: () => inspectAgentModel(sessionId, toParticipantIds, speakAsParticipantId),
            applyDefault: applyAgentDefault,
            onAutoBound: (candidate) => {
                toast.success(
                    t("chat.providerAutoBound", {
                        agent: candidate.agentName,
                        model: `${candidate.provider} · ${candidate.model}`,
                    }),
                );
            },
            onGuide: (issue, canAutoBind) => {
                providerBindingGuide.value = {
                    agentName: issue.agentName,
                    detail: issue.detail ?? null,
                    canAutoBind,
                };
            },
        });
    }

    async function retryProviderBindingGuide(): Promise<void> {
        providerBindingGuide.value = null;
        const pending = pendingProviderBindingSend.value;
        if (!pending) return;
        const bound = await guardProviderBinding(opts.sessionId(), pending?.[5], pending?.[3]);
        if (!bound) return;
        pendingProviderBindingSend.value = null;
        await opts.send(...pending);
    }

    function closeProviderBindingGuide(): void {
        providerBindingGuide.value = null;
        const pending = pendingProviderBindingSend.value;
        pendingProviderBindingSend.value = null;
        if (pending?.[0]) restoreDraft(pending[0]);
    }

    function restoreDraft(text: string): void {
        chatStore.setDraft(opts.sessionId(), text);
        input.value?.setDraft?.(text);
    }

    /**
     * task-2284: the failed message itself is the replay source. The caller passes the
     * exact durable content/delivery; after auto-bind (or an already-ready Agent) the
     * same send is replayed once. If the profile cannot supply a candidate, the guide
     * stays open instead of retrying forever.
     */
    async function repairProviderForRequest(request: {
        prompt: string;
        attachments?: AttachmentFile[];
        branchId?: string;
        speakAsParticipantId?: string;
        cc?: string[];
        toParticipantIds?: string[];
    }): Promise<boolean> {
        const pending: [string, AttachmentFile[]?, string?, string?, string[]?, string[]?] = [
            request.prompt,
            request.attachments,
            request.branchId,
            request.speakAsParticipantId,
            request.cc,
            request.toParticipantIds,
        ];
        pendingProviderBindingSend.value = pending;
        const ready = await guardProviderBinding(
            opts.sessionId(),
            request.toParticipantIds,
            request.speakAsParticipantId,
        );
        if (!ready) return false;
        pendingProviderBindingSend.value = null;
        await opts.send(...pending);
        return true;
    }

    async function openProviderSettings(): Promise<void> {
        providerBindingGuide.value = null;
        const pending = pendingProviderBindingSend.value;
        pendingProviderBindingSend.value = null;
        if (pending?.[0]) restoreDraft(pending[0]);
        try {
            await router.push(settingsDomainPath("user", "model-config"));
        } catch (cause) {
            logger.error("Failed to open provider settings", cause);
        }
    }

    return {
        pendingProviderBindingSend,
        providerBindingGuide,
        guardProviderBinding,
        retryProviderBindingGuide,
        repairProviderForRequest,
        closeProviderBindingGuide,
        openProviderSettings,
    };
}
