package com.cc01cc.p.xihe.cp.audit;

import java.time.Instant;
import java.util.UUID;

/**
 * One workspace governance-log row from {@code audit_logs}.
 *
 * <p>This is deliberately not the four-domain {@code AuditEntry}: the columns and semantics differ
 * (action/resource/actor rather than type/status/summary). {@code requestId} is intentionally part
 * of this DTO so a workspace auditor can correlate one governance event with the request log;
 * {@code detail} is already redacted and bounded by {@link AuditRedaction}.</p>
 */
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
