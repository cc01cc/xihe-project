import type { TypedTranslate } from "@/i18n/useT";

import { computed, nextTick, watch, type Ref } from "vue";
import type { SessionParticipantView } from "../../../../types/participant";

/**
 * 零 Agent 会话的成员面板聚焦（每会话一次），以及空态建议文案。
 */
export function useChatPanelPrompts(deps: {
    sessionId: () => string;
    autoFocusMembers: () => boolean;
    rosterSessionId: () => string | null;
    participants: () => SessionParticipantView[] | null;
    hasAgentRecipient: Ref<boolean>;
    openMembersPanel: () => void;
    hasDefaultTo: Ref<boolean>;
    workspaceScoped: () => boolean;
    t: TypedTranslate;
}) {
    const zeroAgentFocusHandled = new Set<string>();
    watch(
        [
            deps.sessionId,
            deps.autoFocusMembers,
            deps.rosterSessionId,
            deps.participants,
            deps.hasAgentRecipient,
        ],
        ([sessionId, autoFocusMembers, rosterSessionId, participants, hasDefault]) => {
            if (!sessionId || rosterSessionId !== sessionId || participants === null) return;
            if (hasDefault || !autoFocusMembers || zeroAgentFocusHandled.has(sessionId)) return;
            zeroAgentFocusHandled.add(sessionId);
            void nextTick(deps.openMembersPanel);
        },
        { immediate: true, flush: "post" },
    );

    const suggestions = computed(() =>
        deps.workspaceScoped()
            ? [
                  deps.t("chat.suggest.listFiles"),
                  deps.t("chat.suggest.openReadme"),
                  deps.t("chat.suggest.explainSelection"),
                  deps.t("chat.suggest.workspaceEnv"),
              ]
            : [
                  deps.t("chat.suggest.weather"),
                  deps.t("chat.suggest.writeEmail"),
                  deps.t("chat.suggest.explainConcept"),
                  deps.t("chat.suggest.summarizeCode"),
              ],
    );

    return { suggestions };
}
