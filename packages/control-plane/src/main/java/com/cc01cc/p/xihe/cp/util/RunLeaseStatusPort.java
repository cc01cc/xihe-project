package com.cc01cc.p.xihe.cp.util;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * The smallest run-status contract needed by facilities that must not depend on
 * the chat application slice.
 *
 * <p>The chat module owns the implementation and the active-status vocabulary;
 * consumers receive only the bounded fields needed to verify a run lease.</p>
 */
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
