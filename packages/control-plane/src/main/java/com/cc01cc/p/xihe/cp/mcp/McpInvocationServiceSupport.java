package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.mcp.entity.McpDispatchHistory;
import com.cc01cc.p.xihe.cp.mcp.repository.McpDispatchHistoryRepository;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/** Extracted helpers. */
final class McpInvocationServiceSupport {
    private static final Logger logger = LoggerFactory.getLogger(McpInvocationService.class);
    private final McpInvocationService owner;
    private final McpDispatchHistoryRepository history;
    private final TerminalSandboxRegistry terminalSandboxes;

    McpInvocationServiceSupport(McpInvocationService owner, McpDispatchHistoryRepository history,
                                TerminalSandboxRegistry terminalSandboxes) {
        this.owner = owner;
        this.history = history;
        this.terminalSandboxes = terminalSandboxes;
    }
    TerminalSandboxRegistry requireTerminalRegistry() {
        if (terminalSandboxes == null) {
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "TERMINAL_REGISTRY_UNAVAILABLE",
                    "terminal registry is unavailable");
        }
        return terminalSandboxes;
    }
    TerminalSandboxRegistry terminalRegistryOrNull() {
        return terminalSandboxes;
    }
    void appendHistory(UUID invocationId, UUID attemptId, String eventType,
                               String fromStatus, String toStatus, String actorType, String payload) {
        try {
            McpDispatchHistory row = new McpDispatchHistory();
            row.setId(UUID.randomUUID());
            row.setInvocationId(invocationId);
            row.setAttemptId(attemptId);
            row.setSequence(history.findMaxSequence(invocationId) + 1);
            row.setEventType(eventType);
            row.setFromStatus(fromStatus);
            row.setToStatus(toStatus);
            row.setActorType(actorType);
            row.setPayload(payload);
            history.save(row);
        } catch (RuntimeException e) {
            McpInvocationService.logger.error("[LIFECYCLE] service=cp event=mcp_dispatch_history_failed invocationId={} eventType={} failureType={}",
                    invocationId, eventType, e.getClass().getName(), e);
        }
    }
    static Optional<UUID> canonicalUuid(String raw) {
        String canonical = canonicalUuidString(raw);
        if (canonical == null) {
            return Optional.empty();
        }
        return Optional.of(UUID.fromString(canonical));
    }
    static String canonicalUuidString(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim()).toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
    static String boundedPreview(String raw) {
        if (raw == null) {
            return null;
        }
        return raw.length() <= PreviewLimits.ARGUMENTS_PREVIEW_CHARS
                ? raw
                : raw.substring(0, PreviewLimits.ARGUMENTS_PREVIEW_CHARS);
    }
}
