package com.cc01cc.p.xihe.cp.audit;

import java.time.Instant;
import java.util.UUID;

/**
 * task-2182: one row of the instance operation record, projected from
 * {@code v_instance_audit_entries}.
 *
 * <p>The view carries audit_logs and config_audit with the same column set so the list can be a
 * single paged SELECT. {@code details} / {@code oldValue} / {@code newValue} stay raw here; only
 * {@link AuditInstanceReadService} turns them into the wire whitelist. {@code actorUserId} and
 * {@code workspaceId} are nullable because audit_logs keeps both columns nullable: the instance
 * operation record includes instance-level rows that never had a workspace, and it never invents one.</p>
 */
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
