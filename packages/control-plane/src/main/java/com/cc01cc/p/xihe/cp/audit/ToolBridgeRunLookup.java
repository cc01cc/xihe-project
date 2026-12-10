package com.cc01cc.p.xihe.cp.audit;

import org.springframework.security.core.Authentication;

import java.util.Optional;
import java.util.UUID;

/** Port for resolving run attribution without coupling {@code audit} to {@code chat} or {@code auth}. */
public interface ToolBridgeRunLookup {

    record RunAttribution(String sessionId, String userId, String workspaceId) {
    }

    record RunContext(UUID runId, UUID sessionId) {
    }

    Optional<RunAttribution> findRunAttribution(UUID runId);

    Optional<RunContext> extractRunContext(Authentication authentication);
}
