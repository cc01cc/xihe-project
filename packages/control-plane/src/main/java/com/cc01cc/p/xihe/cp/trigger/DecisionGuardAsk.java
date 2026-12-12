package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import java.util.UUID;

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
