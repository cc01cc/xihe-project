package com.cc01cc.p.xihe.cp.audit;

import java.time.Instant;
import java.util.UUID;

public record AuditEntryRow(
        String type,
        UUID entryId,
        UUID userId,
        UUID sessionId,
        UUID workspaceId,
        UUID runId,
        String status,
        String summary,
        String source,
        String errorCode,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt,
        String terminalOutcome,
        String scope,
        String cancelReason,
        UUID toolCallId,
        UUID approvalRequestId,
        String idempotencyKey,
        UUID requestId,
        String runtimeJobId,
        String details) {}
