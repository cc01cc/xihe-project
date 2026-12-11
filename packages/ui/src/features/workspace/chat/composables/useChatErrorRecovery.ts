import type { Ref } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import router from "../../../../router";
import { logger } from "../../../../lib/logger";
import { workspaceMembersPath, workspaceSessionPath } from "../../../../lib/routes";
import { errorRecoveryForCode, type ErrorRecoveryActionId } from "../../../../lib/errorRecovery";
import { useSessionStore } from "../../../../stores/session";
import type { Message } from "../../../../types";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { encodeComposeDeeplink } from "./useComposeDeeplink";

export interface ChatErrorRecoveryRequest {
    code: string;
    messageId: string;
    action: ErrorRecoveryActionId;
}

/**
 * Wave 4 / task-2284: executes the shared error-recovery action contract.
 *
 * Provider/model repairs replay the durable user turn. Principal/grant repairs open
 * the member/agent surface because the wire carries no safe binding/grant target.
 * Grant recovery then creates a fresh Session and prefills the original prompt through
 * the existing `?compose=` mechanism; it never auto-sends.
 */
export function useChatErrorRecovery(opts: {
    sessionId: () => string;
    messages: Ref<Message[]>;
    failedSendNotice: () => Message | null;
    retryFailedSend: (messageId: string) => Promise<void>;
    handleRetry: (messageId: string) => Promise<void>;
    repairProviderForRequest: (request: {
        prompt: string;
        attachments?: Message["attachments"];
        branchId?: string;
        speakAsParticipantId?: string;
        cc?: string[];
        toParticipantIds?: string[];
    }) => Promise<boolean>;
}) {
    const { t } = useI18n();
    const sessionStore = useSessionStore();
    const participantsStore = useSessionParticipantsStore();

    function activeWorkspaceId(): string | null {
        const routeWorkspace = router.currentRoute.value.params.workspaceId;
        if (typeof routeWorkspace === "string" && routeWorkspace) return routeWorkspace;
        return (
            sessionStore.sessions.find((session) => session.id === opts.sessionId())?.workspaceId ??
            null
        );
    }

    /** The recovery prompt is always the user turn the failed run belongs to. */
    function sourceUserMessage(messageId: string): Message | null {
        const index = opts.messages.value.findIndex((message) => message.id === messageId);
        if (index < 0) return null;
        for (let cursor = index; cursor >= 0; cursor -= 1) {
            const message = opts.messages.value[cursor];
            if (message?.role === "user") return message;
        }
        return null;
    }

    function openAgentManagement(): void {
        const workspaceId = activeWorkspaceId();
        if (!workspaceId) {
            toast.error(t("errors.recoveryUnavailable"));
            return;
        }
        void router.push(workspaceMembersPath(workspaceId));
    }

    async function continueInNewSessionWithPrompt(prompt: string): Promise<void> {
        const workspaceId = activeWorkspaceId();
        const session = sessionStore.sessions.find((item) => item.id === opts.sessionId());
        const agentPrincipalId =
            session?.agentPrincipalId ??
            participantsStore.participants?.find(
                (participant) =>
                    participant.principalKind === "AGENT" &&
                    !participant.disabledAt &&
                    (participant.deliveryDefaults ?? []).includes("to"),
            )?.principalId;
        if (!workspaceId || !agentPrincipalId || !prompt.trim()) {
            toast.error(t("errors.recoveryNewSessionUnavailable"));
            return;
        }
        try {
            const created = await sessionStore.createSession(agentPrincipalId);
            await router.push({
                path: workspaceSessionPath(workspaceId, created.id),
                query: {
                    compose: encodeComposeDeeplink({
                        text: prompt,
                        sessionId: created.id,
                    }),
                },
            });
        } catch (cause) {
            logger.warn("Failed to continue recovery in a new Session", cause);
            toast.error(t("errors.recoveryNewSessionUnavailable"));
        }
    }

    async function handleErrorRecovery(payload: ChatErrorRecoveryRequest): Promise<void> {
        const definition = errorRecoveryForCode(payload.code);
        const source = sourceUserMessage(payload.messageId);
        if (payload.action === "retry") {
            const lastMessage = opts.messages.value[opts.messages.value.length - 1];
            const latestUser = lastMessage ? sourceUserMessage(lastMessage.id) : null;
            if (!source || source.id !== latestUser?.id) {
                toast.error(t("errors.recoveryUnavailable"));
                return;
            }
            if (source.id === payload.messageId && source.runStatus === "failed") {
                await opts.retryFailedSend(source.id);
            } else {
                await opts.handleRetry(payload.messageId);
            }
            return;
        }
        if (payload.action === "new-session") {
            if (!source) {
                toast.error(t("errors.recoveryUnavailable"));
                return;
            }
            await continueInNewSessionWithPrompt(source.content);
            return;
        }
        if (!definition) return;
        if (definition.kind === "provider" || definition.kind === "model") {
            if (!source) {
                toast.error(t("errors.recoveryUnavailable"));
                return;
            }
            await opts.repairProviderForRequest({
                prompt: source.content,
                attachments: source.attachments,
                branchId: source.branchId,
                speakAsParticipantId: source.participantId ?? undefined,
                cc: source.delivery?.cc,
                toParticipantIds: source.delivery?.to,
            });
            return;
        }
        openAgentManagement();
    }

    function handleFailedSendRecovery(payload: {
        code: string;
        messageId: string;
        action: ErrorRecoveryActionId;
    }): void {
        const notice = opts.failedSendNotice();
        if (!notice || notice.id !== payload.messageId || notice.errorCode !== payload.code) return;
        void handleErrorRecovery({
            code: payload.code,
            messageId: notice.id,
            action: payload.action,
        });
    }

    return { handleErrorRecovery, handleFailedSendRecovery };
}
