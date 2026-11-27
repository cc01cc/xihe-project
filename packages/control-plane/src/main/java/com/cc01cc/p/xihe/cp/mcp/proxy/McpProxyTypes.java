package com.cc01cc.p.xihe.cp.mcp.proxy;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import com.cc01cc.p.xihe.cp.mcp.LineageInvocationService;

/**
 * task-1264（第二刀·使能刀）：{@code McpProxyController} 与其拆分出的各段共享的 15 个内部类型。
 *
 * <p>它们原本是 Controller 的 private 嵌套 record/enum，被各段方法体大量引用（连同其访问器）。
 * 提到本类的 public static 类型后，Controller 只加一行 {@code import}，方法体零改动；
 * 后续各段（Discover/Invoke/Dispatch/Transport/Approval）因此天然共享同一份类型定义，
 * 不需要在每个新类里复制一遍（副本会各自漂移）。
 */
public final class McpProxyTypes {

    private McpProxyTypes() {
    }

    public static record AccessContext(
            String workspaceId, String userId, String applicationSessionId,
            boolean internalService) {
        public String auditSessionId() {
            return applicationSessionId == null ? "mcp-init" : applicationSessionId;
        }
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

    public static record McpDispatch(String toolCallId, UUID invocationId, UUID dispatchAttemptId,
                               LineageInvocationService.Reservation lineageReservation) {}

    public static enum McpResultKind { COMPLETED, TOOL_ERROR, PROTOCOL_ERROR }

    public static record McpResult(McpResultKind kind, String errorCode) {}

    public static record TeamTaskToolArguments(
            String taskId, String action, Long expectedRevision,
            String ownerSessionId, String subject, String description, String status,
            List<String> blockedBy, List<String> writeScopes) {
    }

    public static record ForwardWait(
            long seconds, String source, String valueOrigin, Long overriddenValue,
            String toolName, String toolCallId, String runId) {

        public ForwardWait withIdentity(String toolName, String toolCallId, String runId) {
            return new ForwardWait(seconds, source, valueOrigin, overriddenValue, toolName, toolCallId, runId);
        }
    }

    public static record JobTimeoutConfig(long defaultSecs, long maxSecs, String defaultOrigin, String maxOrigin) {}
}
