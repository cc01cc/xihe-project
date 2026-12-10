package com.cc01cc.p.xihe.cp.workspace.service;


import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import java.util.List;
import java.util.UUID;
import java.util.Optional;

/**
 * WorkspaceAccessSupport — split out of {@link WorkspaceService} (task-1266 第 1 波 1b).
 *
 * <p>Behavior-neutral move: repositories, transaction boundaries and error codes stay owned by
 * the core service; this class reaches them through {@code s}.</p>
 */
class WorkspaceAccessSupport {
    private final WorkspaceService s;

    WorkspaceAccessSupport(WorkspaceService s) {
        this.s = s;
    }

    public Optional<Workspace> firstActiveWorkspace(String userId) {
        if (userId == null || userId.isBlank()) {
            return Optional.empty();
        }
        try {
            return memberWorkspaces(UUID.fromString(userId)).stream().findFirst();
        } catch (IllegalArgumentException e) {
            // Non-UUID subjects (legacy service token / tests) have no membership by definition.
            return Optional.empty();
        }
    }

    public Optional<Workspace> findCurrentWorkspace(String userId) {
        return firstActiveWorkspace(userId);
    }

    public Workspace getWorkspace(String id) {
        return requireActiveWorkspace(id);
    }

    public List<Workspace> getWorkspacesByUser(String userId) {
        return memberWorkspaces(UUID.fromString(userId));
    }

    public int countActiveMemberWorkspaces(String userId) {
        if (userId == null || userId.isBlank()) {
            return 0;
        }
        try {
            return memberWorkspaces(UUID.fromString(userId)).size();
        } catch (IllegalArgumentException e) {
            // Non-UUID subject (legacy service token / tests): treat as no workspace.
            return 0;
        }
    }

    List<Workspace> memberWorkspaces(UUID userId) {
        return s.workspaceRepository.findActiveByMemberBinding(userId);
    }

    public Workspace requireActiveWorkspace(String workspaceId) {
        return findActiveWorkspace(workspaceId)
                .orElseThrow(() -> new CpApiException(
                        org.springframework.http.HttpStatus.NOT_FOUND,
                        "WORKSPACE_NOT_FOUND",
                        "Workspace not found"));
    }

    public Optional<Workspace> findActiveWorkspace(String workspaceId) {
        return s.workspaceRepository.findByIdAndDeletedAtIsNull(UUID.fromString(workspaceId));
    }

    public Workspace requireAccessibleWorkspace(String workspaceId, String userId) {
        Workspace workspace = requireActiveWorkspace(workspaceId);
        if (userId == null
                || !s.memberships.isMember(UUID.fromString(workspaceId), UUID.fromString(userId))) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.NOT_FOUND,
                    "WORKSPACE_NOT_FOUND",
                    "Workspace not found");
        }
        return workspace;
    }

    public String requireContextWorkspace(String workspaceId, String userId) {
        String normalized = TenantContext.normalizeWorkspaceId(workspaceId);
        if (normalized == null || !isWorkspaceMember(normalized, userId)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.FORBIDDEN,
                    "WORKSPACE_FORBIDDEN",
                    "Workspace access denied");
        }
        return normalized;
    }

    public boolean isWorkspaceMember(String workspaceId, String userId) {
        if (userId == null) {
            return false;
        }
        UUID workspaceUuid = UUID.fromString(workspaceId);
        return s.workspaceRepository.findByIdAndDeletedAtIsNull(workspaceUuid).isPresent()
                && s.memberships.isMember(workspaceUuid, UUID.fromString(userId));
    }

    public void requireOwnerOrMemberAccess(String workspaceId, String userId) {
        Workspace workspace = s.workspaceRepository.findById(UUID.fromString(workspaceId))
                .orElseThrow(() -> new IllegalArgumentException("workspace_not_found"));
        if (userId == null || !s.memberships.isMember(workspace.getId(), UUID.fromString(userId))) {
            throw new IllegalArgumentException("workspace_forbidden");
        }
    }

    public String ownerIdOf(UUID workspaceId) {
        return s.memberships.ownerOf(workspaceId).map(UUID::toString).orElse(null);
    }

    public String resolveWorkspaceRole(String workspaceId, String userId) {
        if (userId == null) {
            return null;
        }
        return s.memberships.roleOf(UUID.fromString(workspaceId), UUID.fromString(userId))
                .map(WorkspaceRole::canonicalName)
                .orElse(null);
    }

    void requireOwnerOrAdmin(Workspace workspace, String actorId) {
        boolean isOwner = s.memberships.isOwner(workspace.getId(), UUID.fromString(actorId));
        UUID actorUuid = UUID.fromString(actorId);
        boolean isWsAdmin = s.authzContext.capabilitiesFor(actorUuid).canWorkspaceAdmin(workspace.getId());
        if (!isOwner && !isWsAdmin) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.FORBIDDEN,
                    "WORKSPACE_FORBIDDEN",
                    "Only the workspace owner or a workspace admin can manage roots");
        }
    }

    void ensureOwner(Workspace workspace, String ownerId) {
        UUID actor;
        try {
            actor = ownerId == null ? null : UUID.fromString(ownerId);
        } catch (IllegalArgumentException invalidOwner) {
            actor = null;
        }
        if (actor == null || !s.memberships.isOwner(workspace.getId(), actor)) {
            throw new CpApiException(
                    org.springframework.http.HttpStatus.NOT_FOUND,
                    "WORKSPACE_NOT_FOUND",
                    "Workspace not found");
        }
    }

    static UUID parseSubjectOrNull(String subjectId) {
        try {
            return subjectId == null ? null : UUID.fromString(subjectId);
        } catch (IllegalArgumentException invalidSubject) {
            return null;
        }
    }
}
