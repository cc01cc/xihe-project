package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.util.UUID;

@Component
public class AccessScopeResolver {
    private static final Logger logger = LoggerFactory.getLogger(AccessScopeResolver.class);
    private final WorkspaceRepository workspaceRepository;
    private final WorkspaceMembershipService memberships;
    private final AuthzContext authzContext;
    public AccessScopeResolver(WorkspaceRepository workspaceRepository,
                               WorkspaceMembershipService memberships,
                               AuthzContext authzContext) {
        this.workspaceRepository = workspaceRepository;
        this.memberships = memberships;
        this.authzContext = authzContext;
    }
    public AccessScope resolveRequestScope() {
        String workspaceId = TenantContext.getWorkspaceId();
        if (workspaceId == null || workspaceId.isBlank()) {
            return AccessScope.instance();
        }
        return AccessScope.workspace(parseWorkspaceId(workspaceId));
    }
    public AccessScope resolveRouteScope(String routeWorkspaceId) {
        return resolveMemberWorkspaceScope(routeWorkspaceId, "route");
    }
    public AccessScope resolveResourceScope(String ownerWorkspaceId) {
        return resolveMemberWorkspaceScope(ownerWorkspaceId, "resource");
    }
    private AccessScope resolveMemberWorkspaceScope(String rawWorkspaceId, String origin) {
        String normalized = TenantContext.normalizeWorkspaceId(rawWorkspaceId);
        if (normalized == null) {
            return resolveRequestScope();
        }
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "WORKSPACE_FORBIDDEN",
                    "Workspace access denied");
        }
        UUID workspaceId = parseWorkspaceId(normalized);
        UUID userUuid;
        try {
            userUuid = UUID.fromString(userId);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "WORKSPACE_FORBIDDEN",
                    "Workspace access denied");
        }
        boolean active = workspaceRepository.findByIdAndDeletedAtIsNull(workspaceId).isPresent();
        boolean member = memberships.isMember(workspaceId, userUuid);
        boolean workspaceAdmin = !member && authzContext.canWorkspaceAdmin(userUuid, workspaceId);
        if (!active || !(member || workspaceAdmin)) {
            logger.warn("[POLICY] event=scope_resolution_denied origin={} reason=not_member", origin);
            throw new CpApiException(HttpStatus.FORBIDDEN, "WORKSPACE_FORBIDDEN",
                    "Workspace access denied");
        }
        return AccessScope.workspace(workspaceId);
    }
    public void requireClientScopeConsistent(AccessScope resolved, String requestedScopeType,
                                             String requestedScopeId) {
        if (requestedScopeType == null || requestedScopeType.isBlank()) {
            return;
        }
        String expectedType = resolved.type();
        String expectedId = resolved.isInstance() ? null : resolved.id().toString();
        String requestedId;
        try {
            requestedId = TenantContext.normalizeWorkspaceId(requestedScopeId);
        } catch (CpApiException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_SCOPE",
                    "scopeId must be a workspace UUID");
        }
        boolean typeMatches = expectedType.equals(requestedScopeType.trim());
        boolean idMatches = resolved.isInstance() ? requestedId == null
                : requestedId != null && requestedId.equalsIgnoreCase(expectedId);
        if (!typeMatches || !idMatches) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_SCOPE",
                    "The requested scope does not match the resolved request scope");
        }
    }
    private static UUID parseWorkspaceId(String workspaceId) {
        try {
            return UUID.fromString(workspaceId);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_SCOPE",
                    "scopeId must be a workspace UUID");
        }
    }
}
