package com.cc01cc.p.xihe.cp.mcp.proxy;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.mcp.LineageInvocationService;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.AccessContext;

public final class McpProxyTypes {
    private McpProxyTypes() {
    }
    public static record DependencyFailure(
            HttpStatus status, String code, String dependency, String reason,
            boolean retryable, String detail, Integer upstreamStatus) {
    }
    public static record GitToolArguments(List<String> paths, int limit, String range) {
    }
    public static record SystemToolSurface(List<Map<String, Object>> tools, DependencyFailure failure) {
    }
    public static record MappingRefresh(
            long generation, int stdioMerged, int stdioFailed, int remoteFailed,
            DependencyFailure failure, List<Map<String, Object>> remoteDiagnostics) {
    }
    public static record RemoteServerFailure(String reason, Integer upstreamStatus, boolean retryable) {
    }
    public static record RemoteToolFetch(List<Map<String, Object>> tools, DependencyFailure failure,
                                   RemoteServerFailure remoteFailure) {
    }
    public static record RebuildOutcome(String serverId, boolean rebuilt, DependencyFailure failure) {
    }
    public static record AuthorizationResult(AccessContext context, ResponseEntity<String> failure) {
        public static AuthorizationResult success(AccessContext context) {
            return new AuthorizationResult(context, null);
        }
        public static AuthorizationResult failure(ResponseEntity<String> failure) {
            return new AuthorizationResult(null, failure);
        }
        public boolean allowed() {
            return context != null;
        }
    }
    public static record McpDispatch(String toolName, String toolCallId, UUID invocationId, UUID dispatchAttemptId,
                               LineageInvocationService.Reservation lineageReservation,
                               boolean terminalProjection) {}
    public static enum McpResultKind { COMPLETED, TOOL_ERROR, PROTOCOL_ERROR }
    public static record McpResult(McpResultKind kind, String errorCode) {}
    public static record TeamTaskToolArguments(
            String taskId, String action, Long expectedRevision,
            String ownerSessionId, String subject, String description, String status,
            List<String> blockedBy, List<String> writeScopes) {
    }
    public static record JobTimeoutConfig(long defaultSecs, long maxSecs, String defaultOrigin, String maxOrigin) {}
}
