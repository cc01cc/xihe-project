package com.cc01cc.p.xihe.cp.event;

import tools.jackson.databind.node.ObjectNode;
import java.util.UUID;

public interface TriggerAutomationPort {
    UUID createSystemAutomation(CreateRequest request);
    void cancelPending(UUID subscriptionId, String reason);
    void replaceActionSpec(ActionSpecReplacement request);
    record CreateRequest(
            UUID workspaceId,
            String ownerPrincipalKind,
            UUID ownerPrincipalId,
            TriggerTypes.EventType eventType,
            ObjectNode filter,
            TriggerTypes.ActionKind actionKind,
            ObjectNode actionSpec,
            String createdByPrincipalKind,
            UUID createdByPrincipalId) {
    }
    record ActionSpecReplacement(UUID subscriptionId, ObjectNode actionSpec) {
    }
}
