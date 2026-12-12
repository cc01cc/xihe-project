package com.cc01cc.p.xihe.cp.audit;

import java.time.Instant;
import java.util.UUID;

public record AuditInstanceRow(
        String entryType,
        String source,
        UUID entryId,
        String action,
        String resourceType,
        String resourceId,
        UUID actorUserId,
        UUID onBehalfOfUserId,
        UUID workspaceId,
        String details,
        Instant createdAt,
        String requestId,
        String environment,
        String layer,
        String domain,
        String configKey,
        String oldValue,
        String newValue) {}
