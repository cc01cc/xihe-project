package com.cc01cc.p.xihe.cp.trigger;

import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * task-1912: the value object of one applied guard-surface advice.
 *
 * <p>It is the trigger slice's own type (not a chat type) because the executor that produces it
 * lives in {@code cp.trigger}: the apply path is a trigger action outcome, and the chat side only
 * supplies the authority facts and the narrowing decision through a ports. Keeping the record here
 * preserves the slice direction {@code trigger → port → chat} instead of importing chat back.</p>
 *
 * @param beforeDoc the assembled surface as the producer published it
 * @param afterDoc  the narrowed surface this apply made effective
 * @param grantRefs bounded identifiers of the org-unit bindings that supplied the grant
 */
public record GuardSurfaceApplyRecord(
        UUID id,
        UUID workspaceId,
        UUID runId,
        UUID sessionId,
        UUID deliveryId,
        UUID guardPrincipalId,
        String advisorKind,
        String surface,
        String eventType,
        List<String> grantRefs,
        ObjectNode beforeDoc,
        ObjectNode afterDoc,
        String status,
        String reason,
        Instant appliedAt,
        Instant revertedAt) {

    public static final String STATUS_APPLIED = "applied";
    public static final String STATUS_REVERTED = "reverted";

    public boolean applied() {
        return STATUS_APPLIED.equals(status);
    }
}
