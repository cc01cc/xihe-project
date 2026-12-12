package com.cc01cc.p.xihe.cp.audit;

import java.time.Instant;
import java.util.UUID;

public record WorkspaceAuditEntry(
        UUID id,
        String action,
        String resourceType,
        String resourceId,
        UUID actorUserId,
        String auditScope,
        String requestId,
        Instant createdAt,
        String detail) {}
