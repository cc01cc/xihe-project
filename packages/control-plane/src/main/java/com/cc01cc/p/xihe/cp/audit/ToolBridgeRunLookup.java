package com.cc01cc.p.xihe.cp.audit;

import org.springframework.security.core.Authentication;
import java.util.Optional;
import java.util.UUID;

public interface ToolBridgeRunLookup {
    record RunAttribution(String sessionId, String userId, String workspaceId) {
    }
    record RunContext(UUID runId, UUID sessionId) {
    }
    Optional<RunAttribution> findRunAttribution(UUID runId);
    Optional<RunContext> extractRunContext(Authentication authentication);
}
