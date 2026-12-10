package com.cc01cc.p.xihe.cp.workspace.entity;


import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * task-1689: one member's initial permission template for future sessions.
 *
 * <p>This row is never consulted by the runtime authorization path. A Session copies the
 * intersection with the member's live base into {@code session_participants.session_permission};
 * later edits to this row therefore do not rewrite existing sessions.</p>
 */
@Entity
@Table(name = "workspace_member_permission_defaults")
public class WorkspaceMemberPermissionDefault {

    @Id
    private UUID id;

    @Column(name = "workspace_id", nullable = false, updatable = false)
    private UUID workspaceId;

    @Column(name = "principal_kind", nullable = false, updatable = false)
    private String principalKind;

    @Column(name = "principal_id", nullable = false, updatable = false)
    private UUID principalId;

    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.ARRAY)
    @Column(name = "permission", nullable = false, columnDefinition = "text array")
    private String[] permission;

    @Column(name = "updated_by")
    private UUID updatedBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public WorkspaceMemberPermissionDefault() {}

    public WorkspaceMemberPermissionDefault(UUID workspaceId, String principalKind,
                                            UUID principalId, String[] permission,
                                            UUID updatedBy) {
        this.id = UUID.randomUUID();
        this.workspaceId = workspaceId;
        this.principalKind = principalKind;
        this.principalId = principalId;
        this.permission = permission == null ? new String[0] : permission.clone();
        this.updatedBy = updatedBy;
    }

    @PrePersist
    protected void onCreate() {
        Instant now = Instant.now();
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public UUID getId() {
        return id;
    }

    public UUID getWorkspaceId() {
        return workspaceId;
    }

    public String getPrincipalKind() {
        return principalKind;
    }

    public UUID getPrincipalId() {
        return principalId;
    }

    public String[] getPermission() {
        return permission == null ? null : permission.clone();
    }

    public void setPermission(String[] permission) {
        this.permission = permission == null ? new String[0] : permission.clone();
    }

    public UUID getUpdatedBy() {
        return updatedBy;
    }

    public void setUpdatedBy(UUID updatedBy) {
        this.updatedBy = updatedBy;
    }
}
