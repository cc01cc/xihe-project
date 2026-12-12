package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionRepository;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/** Visibility and manageability rules for provider connections. */
final class ProviderConnectionAuthority {
    private final ProviderConnectionRepository repository;
    private final RequesterAuthority requesterAuthority;
    private final InstanceIdentityService instanceIdentity;
    private final ProviderCredentialAccess credentialAccess;

    ProviderConnectionAuthority(ProviderConnectionRepository repository,
                               RequesterAuthority requesterAuthority,
                               InstanceIdentityService instanceIdentity,
                               ProviderCredentialAccess credentialAccess) {
        this.repository = repository;
        this.requesterAuthority = requesterAuthority;
        this.instanceIdentity = instanceIdentity;
        this.credentialAccess = credentialAccess;
    }

    ProviderConnection requireVisible(String id) {
        ProviderConnection connection = repository.findById(UUID.fromString(id))
                .orElseThrow(() -> new IllegalArgumentException("Provider connection not found"));
        String userId = requireUserId();
        return requireVisible(connection, userId, TenantContext.getWorkspaceId());
    }

    ProviderConnection requireVisibleForRun(String id, String userId, String workspaceId) {
        ProviderConnection connection = repository.findById(UUID.fromString(id))
                .orElseThrow(() -> new IllegalArgumentException("Provider connection not found"));
        if (ProviderConnection.OWNER_USER.equals(connection.getOwnerType())
                && userId != null && userId.equals(connection.getOwnerId())) {
            return connection;
        }
        if (ProviderConnection.OWNER_WORKSPACE.equals(connection.getOwnerType())
                && workspaceId != null && workspaceId.equals(connection.getOwnerId())) {
            return connection;
        }
        return requireVisible(connection, requireUserId(), TenantContext.getWorkspaceId());
    }

    private ProviderConnection requireVisible(ProviderConnection connection, String userId,
                                              String workspaceId) {
        if (ProviderConnection.OWNER_USER.equals(connection.getOwnerType())
                && userId.equals(connection.getOwnerId())) {
            return connection;
        }
        if (ProviderConnection.OWNER_WORKSPACE.equals(connection.getOwnerType())
                && connection.getOwnerId().equals(workspaceId)) {
            return connection;
        }
        if (ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())) {
            if (instanceIdentity.isInstanceOwnerId(connection.getOwnerId())
                    && isInstanceAdmin()) {
                return connection;
            }
            throw forbidden("Instance provider connection is not accessible");
        }
        throw new IllegalArgumentException("Provider connection is not accessible");
    }

    ProviderConnection requireUsable(String id) {
        ProviderConnection connection = requireVisible(id);
        if (!connection.isEnabled() || !ProviderConnection.STATUS_READY.equals(connection.getStatus())) {
            throw new IllegalArgumentException("Provider connection is not ready");
        }
        return connection;
    }

    ProviderConnection requireUsableForOwner(String id, String userId, String workspaceId) {
        ProviderConnection connection = repository.findById(UUID.fromString(id))
                .orElseThrow(() -> new IllegalArgumentException("Provider connection not found"));
        boolean visible = (ProviderConnection.OWNER_USER.equals(connection.getOwnerType())
                && connection.getOwnerId().equals(userId))
                || (ProviderConnection.OWNER_WORKSPACE.equals(connection.getOwnerType())
                && connection.getOwnerId().equals(workspaceId))
                || (ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())
                && instanceIdentity.isInstanceOwnerId(connection.getOwnerId())
                && userId != null && !userId.isBlank());
        if (!visible || !connection.isEnabled() || !ProviderConnection.STATUS_READY.equals(connection.getStatus())) {
            throw new IllegalArgumentException("Provider connection is not ready or not accessible");
        }
        return connection;
    }

    void ensureCanManage(ProviderConnection connection) {
        if (ProviderConnection.OWNER_USER.equals(connection.getOwnerType())) {
            if (!requireUserId().equals(connection.getOwnerId())) {
                throw new IllegalArgumentException("Provider connection is not writable");
            }
            return;
        }
        if (ProviderConnection.OWNER_WORKSPACE.equals(connection.getOwnerType())) {
            String role = TenantContext.getWorkspaceRole();
            if (!connection.getOwnerId().equals(TenantContext.getWorkspaceId())
                    || !(WorkspaceRole.canWrite(role)
                    || canManageProviderConnections())) {
                throw new IllegalArgumentException("Workspace provider connection is not writable");
            }
            return;
        }
        if (ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())) {
            if (!instanceIdentity.isInstanceOwnerId(connection.getOwnerId())
                    || !isInstanceAdmin()) {
                throw forbidden("Instance provider connection is not writable");
            }
            return;
        }
        throw new IllegalArgumentException("Provider connection owner type is not writable");
    }

    boolean isInstanceAdmin() {
        return requesterAuthority.holdsCapabilityAtom(PermissionAtomCatalog.CAP_INSTANCE_ADMIN);
    }

    static CpApiException forbidden(String detail) {
        return new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", detail);
    }

    void requireInstanceOwnCredential(UUID credentialId, String userId) {
        com.cc01cc.p.xihe.cp.credentials.entity.Credential credential =
                credentialAccess.findUsable(credentialId).orElse(null);
        if (credential == null
                || !com.cc01cc.p.xihe.cp.credentials.entity.Credential.OWNER_USER.equals(credential.getOwnerType())
                || userId == null || !userId.equalsIgnoreCase(credential.getOwnerId())) {
            throw new IllegalArgumentException(
                    "Instance connections must link the admin's own active lease-tier USER credential");
        }
    }

    private boolean canManageProviderConnections() {
        String actor = TenantContext.getUserId();
        if (actor == null) {
            return false;
        }
        try {
            UUID subject = UUID.fromString(actor);
            String workspace = TenantContext.getWorkspaceId();
            UUID workspaceUuid = workspace == null || workspace.isBlank()
                    ? null : UUID.fromString(workspace);
            return requesterAuthority.holdsActionAtom(subject,
                    ToolFaceRegistry.ACTION_MANAGE_PROVIDER_CONNECTIONS, workspaceUuid);
        } catch (IllegalArgumentException invalidIdentity) {
            return false;
        }
    }

    String resolveOwnerId(String scope, String userId) {
        if (ProviderConnection.OWNER_USER.equals(scope)) {
            return userId;
        }
        if (ProviderConnection.OWNER_INSTANCE.equals(scope)) {
            if (!isInstanceAdmin()) {
                throw forbidden("Instance provider connections require cap:instance:admin");
            }
            return instanceIdentity.ownerId();
        }
        if (ProviderConnection.OWNER_WORKSPACE.equals(scope)) {
            String workspaceId = TenantContext.getWorkspaceId();
            String role = TenantContext.getWorkspaceRole();
            if (workspaceId == null || !(WorkspaceRole.canWrite(role)
                    || canManageProviderConnections())) {
                throw new IllegalArgumentException("Workspace editor permission is required");
            }
            return workspaceId;
        }
        throw new IllegalArgumentException("Unsupported provider connection scope");
    }

    String normalizeScope(String scope) {
        String normalized = scope == null || scope.isBlank()
                ? ProviderConnection.OWNER_USER : scope.trim().toUpperCase(Locale.ROOT);
        if (!ProviderConnection.OWNER_USER.equals(normalized)
                && !ProviderConnection.OWNER_WORKSPACE.equals(normalized)
                && !ProviderConnection.OWNER_INSTANCE.equals(normalized)) {
            throw new IllegalArgumentException("Unsupported provider connection scope");
        }
        return normalized;
    }

    String requireUserId() {
        String userId = TenantContext.getUserId();
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("Authentication required");
        }
        return userId;
    }
}
