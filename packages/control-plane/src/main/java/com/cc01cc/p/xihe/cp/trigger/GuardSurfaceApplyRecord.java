package com.cc01cc.p.xihe.cp.trigger;

import tools.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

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
