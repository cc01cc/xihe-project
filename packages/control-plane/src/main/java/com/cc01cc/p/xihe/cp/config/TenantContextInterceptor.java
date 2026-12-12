package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import tools.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class TenantContextInterceptor implements HandlerInterceptor {
    private static final Logger logger = LoggerFactory.getLogger(TenantContextInterceptor.class);
    private static final Pattern WORKSPACE_CONFIG_PATH =
            Pattern.compile("^/api/v1/workspaces/([^/]+)/config(?:/|$)");
    private final JwtTokenProvider jwtTokenProvider;
    private final AccessTokenAuthenticator tokenAuthenticator;
    private final WorkspaceService workspaceService;
    private final ObjectMapper objectMapper;
    private final AuthzContext authzContext;
    public TenantContextInterceptor(JwtTokenProvider jwtTokenProvider,
                                    AccessTokenAuthenticator tokenAuthenticator,
                                    WorkspaceService workspaceService,
                                    ObjectMapper objectMapper,
                                    AuthzContext authzContext) {
        this.jwtTokenProvider = jwtTokenProvider;
        this.tokenAuthenticator = tokenAuthenticator;
        this.workspaceService = workspaceService;
        this.objectMapper = objectMapper;
        this.authzContext = authzContext;
    }
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return true;
        }
        String token = authHeader.substring(7);
        Optional<AccessTokenAuthenticator.AuthenticatedUser> authenticated =
                tokenAuthenticator.authenticate(token);
        if (authenticated.isEmpty()) {
            return true;
        }
        String userId = authenticated.get().userId();
        TenantContext.setUserId(userId);
        TenantContext.setCapabilities(capabilitiesOf(userId));
        if (isTenantExempt(request.getRequestURI())) {
            return true;
        }
        String pathWorkspaceId = workspaceConfigPathId(request.getRequestURI());
        String headerWorkspaceId = pathWorkspaceId != null
                ? null
                : request.getHeader("X-Workspace-Id");
        if (pathWorkspaceId != null) {
            try {
                String workspaceId = TenantContext.normalizeWorkspaceId(pathWorkspaceId);
                if (!workspaceService.isWorkspaceMember(workspaceId, userId)) {
                    return reject(response, HttpStatus.FORBIDDEN, "WORKSPACE_FORBIDDEN",
                            "Workspace access denied");
                }
                applyWorkspace(workspaceId, userId, "path");
                return enforceWorkspaceRole(request, response);
            } catch (CpApiException e) {
                return reject(response, e.getStatus(), e.getCode(), e.getMessage());
            }
        }
        if (headerWorkspaceId != null && !headerWorkspaceId.isBlank()) {
            try {
                String workspaceId = TenantContext.normalizeWorkspaceId(headerWorkspaceId);
                if (!workspaceService.isWorkspaceMember(workspaceId, userId)) {
                    return reject(response, HttpStatus.FORBIDDEN, "WORKSPACE_FORBIDDEN",
                            "Workspace access denied");
                }
                applyWorkspace(workspaceId, userId, "header");
                return enforceWorkspaceRole(request, response);
            } catch (CpApiException e) {
                return reject(response, e.getStatus(), e.getCode(), e.getMessage());
            }
        }
        String legacyClaimWorkspaceId = jwtTokenProvider.getWorkspaceIdFromToken(token);
        if (legacyClaimWorkspaceId != null && !legacyClaimWorkspaceId.isBlank()) {
            try {
                String workspaceId = TenantContext.normalizeWorkspaceId(legacyClaimWorkspaceId);
                if (!workspaceService.isWorkspaceMember(workspaceId, userId)) {
                    return reject(response, HttpStatus.FORBIDDEN, "WORKSPACE_FORBIDDEN",
                            "Workspace access denied");
                }
                applyWorkspace(workspaceId, userId, "claim");
                return enforceWorkspaceRole(request, response);
            } catch (CpApiException e) {
                return reject(response, HttpStatus.FORBIDDEN, "WORKSPACE_FORBIDDEN",
                        "Workspace access denied");
            }
        }
        Optional<Workspace> fallback;
        try {
            fallback = workspaceService.findCurrentWorkspace(userId);
        } catch (IllegalArgumentException e) {
            fallback = Optional.empty();
        }
        if (fallback.isPresent()) {
            applyWorkspace(fallback.get().getId().toString(), userId, "default");
            return enforceWorkspaceRole(request, response);
        }
        return true;
    }
    private static String workspaceConfigPathId(String uri) {
        if (uri == null) {
            return null;
        }
        Matcher matcher = WORKSPACE_CONFIG_PATH.matcher(uri);
        return matcher.find() ? matcher.group(1) : null;
    }
    private java.util.Set<String> capabilitiesOf(String userId) {
        try {
            return authzContext.authoritiesFor(UUID.fromString(userId));
        } catch (IllegalArgumentException e) {
            return java.util.Set.of();
        } catch (RuntimeException e) {
            logger.warn("[TENANT] capability resolution failed, granting none: {}", e.getMessage());
            return java.util.Set.of();
        }
    }
    private boolean enforceWorkspaceRole(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        WorkspaceWriteGuard.Requirement requirement =
                WorkspaceWriteGuard.requirement(request.getMethod(), request.getRequestURI());
        String role = TenantContext.getWorkspaceRole();
        if (WorkspaceWriteGuard.allows(role, requirement)) {
            return true;
        }
        if (requirement == WorkspaceWriteGuard.Requirement.WRITE
                && WorkspaceWriteGuard.allows(role, WorkspaceWriteGuard.Requirement.READ)
                && !WorkspaceWriteGuard.atomsFor(role).isEmpty()) {
            return reject(response, HttpStatus.FORBIDDEN, "WORKSPACE_READ_ONLY",
                    "Viewer cannot modify this workspace");
        }
        return reject(response, HttpStatus.FORBIDDEN, "WORKSPACE_FORBIDDEN",
                "Workspace access denied");
    }
    private void applyWorkspace(String workspaceId, String userId, String source) {
        TenantContext.setWorkspaceId(workspaceId);
        TenantContext.setWorkspaceSource(source);
        String workspaceRole = workspaceService.resolveWorkspaceRole(workspaceId, userId);
        if (workspaceRole != null) {
            TenantContext.setWorkspaceRole(workspaceRole);
        }
        logger.debug("[TENANT] workspace_resolved workspaceId={} source={}", workspaceId, source);
    }
    private boolean isTenantExempt(String uri) {
        return uri == null
                || uri.startsWith("/internal/v1/")
                || uri.startsWith("/api/v1/auth/")
                || uri.equals("/api/v1/auth")
                || uri.startsWith("/api/v1/health");
    }
    private boolean reject(HttpServletResponse response, HttpStatus status,
                           String code, String detail) throws IOException {
        String requestId = UUID.randomUUID().toString();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "https://xihe.dev/problems/" + code.toLowerCase().replace('_', '-'));
        body.put("title", status.getReasonPhrase());
        body.put("status", status.value());
        body.put("code", code);
        body.put("detail", detail);
        body.put("requestId", requestId);
        response.setStatus(status.value());
        response.setContentType("application/problem+json");
        response.setCharacterEncoding(java.nio.charset.StandardCharsets.UTF_8.name());
        response.setHeader("X-Request-Id", requestId);
        response.getWriter().write(objectMapper.writeValueAsString(body));
        return false;
    }
    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        TenantContext.clear();
    }
}
