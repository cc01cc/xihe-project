package com.cc01cc.p.xihe.cp.workspace.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * PLAN-0639 M1: one root of a multi-root workspace.
 *
 * <p>task-2088: every declared root is an independent entity. {@code id} is the stable identity;
 * {@code position} is display order only. A historical row may still use the workspace id as its
 * id, but no consumer may derive primary-root semantics from that equality.</p>
 */
@Entity
@Table(name = "workspace_roots")
public class WorkspaceRoot {

    public static final String ACCESS_READ = "read";
    public static final String ACCESS_WRITE = "write";

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "workspace_id", nullable = false, columnDefinition = "uuid")
    private UUID workspaceId;

    @Column(name = "position", nullable = false)
    private Integer position = 0;

    @Column(name = "alias", length = 128)
    private String alias;

    @Column(name = "host_path", nullable = false, columnDefinition = "TEXT")
    private String hostPath;

    /** D-1982 (V232): the read/write axis of this declared root. */
    @Column(name = "access", nullable = false, length = 8)
    private String access = ACCESS_WRITE;

    @Column(name = "created_by", nullable = false, length = 64)
    private String createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    public WorkspaceRoot() {}

    public WorkspaceRoot(UUID id, UUID workspaceId, Integer position, String hostPath, String createdBy) {
        this.id = id;
        this.workspaceId = workspaceId;
        this.position = position;
        this.hostPath = hostPath;
        this.createdBy = createdBy;
    }

    @PrePersist
    protected void onCreate() {
        createdAt = Instant.now();
    }

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public UUID getWorkspaceId() {
        return workspaceId;
    }

    public void setWorkspaceId(UUID workspaceId) {
        this.workspaceId = workspaceId;
    }

    public Integer getPosition() {
        return position;
    }

    public void setPosition(Integer position) {
        this.position = position;
    }

    public String getAlias() {
        return alias;
    }

    public void setAlias(String alias) {
        this.alias = alias;
    }

    public String getHostPath() {
        return hostPath;
    }

    public void setHostPath(String hostPath) {
        this.hostPath = hostPath;
    }

    public String getAccess() {
        return access;
    }

    public void setAccess(String access) {
        this.access = access;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(Instant deletedAt) {
        this.deletedAt = deletedAt;
    }
}
