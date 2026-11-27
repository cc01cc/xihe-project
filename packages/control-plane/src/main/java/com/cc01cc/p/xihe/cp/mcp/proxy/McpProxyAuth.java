package com.cc01cc.p.xihe.cp.mcp.proxy;

import java.util.Optional;
import java.util.UUID;
import java.util.Set;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.logging.RequestIdFilter;
import com.cc01cc.p.xihe.cp.entity.Workspace;
import com.cc01cc.p.xihe.cp.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.AccessContext;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.AuthorizationResult;
import com.cc01cc.p.xihe.cp.policy.CapabilityAuthorities;
import com.cc01cc.p.xihe.cp.service.SessionService;
import com.cc01cc.p.xihe.cp.service.WorkspaceService;

/**
 * task-1264（刀 3b）：入站鉴权与请求体取值 —— 谁在调用、是否内部服务、run/session 归属核对。
 *
 * <p>{@code authorize} 的 403 语义与 {@code runContext.covers(...)} 三条件是 task-1231 的判据，
 * 切分只搬家不改判据。</p>
 */
public class McpProxyAuth {

    private static final Logger logger = LoggerFactory.getLogger(McpProxyController.class);

    /** PLAN-0559：VIEWER 可调只读工具面（与 runtime 只读集对齐）。 */
    static final Set<String> VIEWER_READ_ONLY_TOOLS = Set.of(
            "read_file", "read_file_range", "list_directory", "get_file_info",
            "glob", "grep", "watch_directory", "extract_pdf_text");

    private final ObjectMapper objectMapper;
    private final WorkspaceService workspaceService;
    private final SessionService sessionService;
    private final McpProxySupport support;

    public McpProxyAuth(ObjectMapper objectMapper, WorkspaceService workspaceService,
            SessionService sessionService, McpProxySupport support) {
        this.objectMapper = objectMapper;
        this.workspaceService = workspaceService;
        this.sessionService = sessionService;
        this.support = support;
    }

    public AuthorizationResult authorize(HttpHeaders headers, String body) {
        if (headerValue(headers, "mcp-session-id") != null) {
            return AuthorizationResult.failure(support.problem(
                    HttpStatus.FORBIDDEN, "MCP_SESSION_INVALID",
                    "The logical MCP endpoint is stateless and does not accept mcp-session-id"));
        }

        String headerWorkspaceId = headerValue(headers, "X-Workspace-Id");
        String bodyWorkspaceId = bodyValue(body, "workspaceId");
        if (conflicts(headerWorkspaceId, bodyWorkspaceId)) {
            return AuthorizationResult.failure(support.problem(
                    HttpStatus.FORBIDDEN, "FORBIDDEN", "Workspace context does not match MCP session"));
        }

        String applicationSessionId = firstNonBlank(
                headerValue(headers, "X-Session-Id"), bodyValue(body, "sessionId"));
        UUID applicationSessionUuid = null;
        if (applicationSessionId != null) {
            try {
                applicationSessionUuid = UUID.fromString(applicationSessionId);
                if (!applicationSessionUuid.toString().equalsIgnoreCase(applicationSessionId)) {
                    throw new IllegalArgumentException("Session ID is not a canonical UUID");
                }
            } catch (IllegalArgumentException e) {
                logger.warn("MCP request rejected: malformed application Session ID requestId={}",
                        MDC.get(RequestIdFilter.MDC_KEY));
                return AuthorizationResult.failure(support.problem(
                        HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found"));
            }
        }
        String claimedUserId = firstNonBlank(
                headerValue(headers, "X-User-Id"), bodyValue(body, "userId"));
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        boolean internalService = isInternalService(authentication);

        String workspaceId;
        String userId;
        if (internalService) {
            // task-1231: the credential is the identity; a contradicting claim is refused, not overridden.
            var runContext = com.cc01cc.p.xihe.cp.auth.AgentRunTokenAuthentication.contextOf(authentication);
            String declaredWorkspaceId = firstNonBlank(headerWorkspaceId, bodyWorkspaceId);
            if (runContext.isPresent() && !runContext.orElseThrow().covers(declaredWorkspaceId, applicationSessionId)) {
                return AuthorizationResult.failure(support.problem(HttpStatus.FORBIDDEN, "RUN_CONTEXT_MISMATCH", "Request context does not match the run credential"));
            }
            workspaceId = runContext.map(com.cc01cc.p.xihe.cp.auth.RunTokenContext::workspaceText).orElse(declaredWorkspaceId);
            if (workspaceId == null) {
                return AuthorizationResult.failure(support.problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Workspace context is required"));
            }

            Workspace workspace;
            try {
                workspace = workspaceService.requireActiveWorkspace(workspaceId);
            } catch (com.cc01cc.p.xihe.cp.config.CpApiException e) {
                return AuthorizationResult.failure(support.problem(e.getStatus(), e.getCode(), e.getMessage()));
            }

            if (applicationSessionId != null) {
                Optional<String> sessionOwner = sessionService.findMcpSessionOwner(
                        applicationSessionUuid, workspaceId, null);
                if (sessionOwner.isEmpty()) {
                    return AuthorizationResult.failure(support.problem(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found"));
                }
                if (claimedUserId != null && !claimedUserId.equals(sessionOwner.orElseThrow())) {
                    return AuthorizationResult.failure(support.problem(
                            HttpStatus.FORBIDDEN, "FORBIDDEN", "Session owner does not match user context"));
                }
                userId = sessionOwner.orElseThrow();
            } else {
                if (claimedUserId != null) {
                    return AuthorizationResult.failure(support.problem(
                            HttpStatus.FORBIDDEN, "FORBIDDEN", "User context requires an owned session"));
                }
                // PLAN-0610 W4b: the owner is the WS_OWNER binding (workspaces.owner_id is gone).
                userId = workspaceService.ownerIdOf(workspace.getId());
                if (userId == null) {
                    return AuthorizationResult.failure(support.problem(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", "Workspace has no owner"));
                }
            }
        } else {
            userId = TenantContext.getUserId();
            // PLAN-0559: the tenant comes from the request context resolved by
            // TenantContextInterceptor (header → legacy claim → default), not
            // from a workspace claim on the user-level access token.
            String effectiveWorkspaceId = TenantContext.getWorkspaceId();
            if (userId == null || effectiveWorkspaceId == null) {
                return AuthorizationResult.failure(support.problem(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED", "Authorization required"));
            }
            if (conflicts(effectiveWorkspaceId, headerWorkspaceId)
                    || conflicts(effectiveWorkspaceId, bodyWorkspaceId)) {
                return AuthorizationResult.failure(support.problem(
                        HttpStatus.FORBIDDEN, "FORBIDDEN", "Workspace context does not match user context"));
            }
            workspaceId = effectiveWorkspaceId;
            if (claimedUserId != null && !claimedUserId.equals(userId)) {
                return AuthorizationResult.failure(support.problem(
                        HttpStatus.FORBIDDEN, "FORBIDDEN", "User context does not match authenticated user"));
            }
            if (applicationSessionId != null) {
                if (sessionService.findMcpSessionOwner(applicationSessionUuid, workspaceId, userId).isEmpty()) {
                    return AuthorizationResult.failure(support.problem(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "Session not found"));
                }
            }
            if ("tools/call".equals(extractMethod(body))
                    && !WorkspaceRole.canWrite(TenantContext.getWorkspaceRole())
                    && !VIEWER_READ_ONLY_TOOLS.contains(extractToolName(body))) {
                return AuthorizationResult.failure(support.problem(
                        HttpStatus.FORBIDDEN, "WORKSPACE_READ_ONLY", "Viewer cannot call this tool"));
            }
        }

        if (!workspaceService.isWorkspaceMember(workspaceId, userId)) {
            return AuthorizationResult.failure(support.problem(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", "Workspace not found"));
        }

        return AuthorizationResult.success(new AccessContext(
                workspaceId, userId, applicationSessionId, internalService));
    }

    public boolean isInternalService(Authentication authentication) {
        return CapabilityAuthorities.hasCapability(authentication,
                CapabilityAuthorities.CAP_INTERNAL_SERVICE);
    }

    public String headerValue(HttpHeaders headers, String name) {
        return firstNonBlank(headers.getFirst(name), null);
    }

    public String bodyValue(String body, String field) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode value = root == null ? null : root.get(field);
            return value != null && value.isTextual() ? firstNonBlank(value.asText(), null) : null;
        } catch (Exception e) {
            logger.debug("Failed to parse MCP request metadata field {}: {}", field, e.getMessage());
            return null;
        }
    }

    public String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    public boolean conflicts(String first, String second) {
        return first != null && second != null && !first.equals(second);
    }

    public String extractJsonPayload(String body) {
        if (body == null) {
            return "{}";
        }
        String trimmed = body.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return trimmed;
        }
        for (String line : trimmed.split("\n")) {
            if (line.startsWith("data:")) {
                String data = line.substring(5).trim();
                if (data.startsWith("{")) {
                    return data;
                }
            }
        }
        return trimmed;
    }

    public String extractMethod(String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            return root.path("method").asText();
        } catch (Exception e) {
            logger.debug("Failed to parse MCP method: {}", e.getMessage());
            return "";
        }
    }

    public String extractToolName(String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            String method = root.path("method").asText();
            if ("tools/call".equals(method)) {
                return root.path("params").path("name").asText();
            }
            return null;
        } catch (Exception e) {
            logger.debug("Failed to extract tool name: {}", e.getMessage());
            return null;
        }
    }

    public String extractBearerToken(HttpHeaders headers) {
        String auth = headers.getFirst("Authorization");
        if (auth != null && auth.startsWith("Bearer ")) {
            return auth.substring(7);
        }
        return null;
    }
}
