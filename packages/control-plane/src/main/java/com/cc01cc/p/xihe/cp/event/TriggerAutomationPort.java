package com.cc01cc.p.xihe.cp.event;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.UUID;

/**
 * Consumer-facing automation registration contract.
 *
 * <p>Schedule and webhook producers need to register one fixed automation subscription for their
 * own fact, and later cancel or re-point that same subscription. They must not reach into the
 * trigger subscription/delivery implementation to do it. This port is implemented in
 * {@code cp.trigger}; every dependent producer therefore depends on the event contract, not on the
 * trigger slice.</p>
 */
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

    /** Re-pointing an existing projection's fixed action; the trigger adapter owns persistence. */
    record ActionSpecReplacement(UUID subscriptionId, ObjectNode actionSpec) {
    }
}
