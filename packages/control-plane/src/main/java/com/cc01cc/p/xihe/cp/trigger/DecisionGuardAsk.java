package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerTypes;

import java.util.UUID;

/**
 * task-1913: one server-derived ask routed to the decision guard.
 *
 * <p>Every field is derived by the producing side — the represented user is never a
 * client-supplied value. The record is shared by the trigger executor (producer) and the chat
 * answerer (evaluator) so both see exactly the same facts.</p>
 */
public record DecisionGuardAsk(
        String sessionId,
        String tool,
        String actionClass,
        DecisionGuardRecord.SubjectKind subjectKind,
        String subjectId,
        String subjectUserId,
        UUID representedUserId,
        UUID guardPrincipalId,
        UUID workspaceId,
        TriggerTypes.EventType eventType,
        String answerBody) {

    public DecisionGuardAsk {
        if (subjectKind == null || subjectId == null || subjectId.isBlank()) {
            throw new IllegalArgumentException("subject identity is required");
        }
    }
}
