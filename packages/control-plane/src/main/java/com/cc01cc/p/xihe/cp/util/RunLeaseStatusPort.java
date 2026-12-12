package com.cc01cc.p.xihe.cp.util;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface RunLeaseStatusPort {
    Optional<RunLeaseStatus> findRunStatus(UUID runId);
    boolean isActiveStatus(String status);
    record RunLeaseStatus(
            UUID id,
            String status,
            String sessionId,
            String userId,
            String workspaceId,
            Instant createdAt,
            Instant updatedAt) {
    }
}
