package com.cc01cc.p.xihe.cp.proxy;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * D-2004 §2: the workspace narrowing. {@code selection == null} means "inherit the instance
 * default", never "no boundary".
 */
@Entity
@Table(name = "proxy_workspace_policy")
public class ProxyWorkspacePolicy {

    @EmbeddedId
    private ProxyWorkspacePolicyId id;

    @Column(length = 74)
    private String selection;

    @Column(nullable = false)
    private long revision = 1L;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public ProxyWorkspacePolicy() {}

    public ProxyWorkspacePolicy(UUID workspaceId, ProxyExitKind exitKind) {
        this.id = new ProxyWorkspacePolicyId(workspaceId, exitKind.wireName());
    }

    @PrePersist
    protected void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public ProxyWorkspacePolicyId getId() { return id; }
    public void setId(ProxyWorkspacePolicyId id) { this.id = id; }

    public String getSelection() { return selection; }
    public void setSelection(String selection) { this.selection = selection; }

    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getUpdatedAt() { return updatedAt; }

    @Embeddable
    public static class ProxyWorkspacePolicyId implements Serializable {

        @Column(name = "workspace_id", columnDefinition = "uuid")
        private UUID workspaceId;

        @Column(name = "exit_kind", length = 32)
        private String exitKind;

        public ProxyWorkspacePolicyId() {}

        public ProxyWorkspacePolicyId(UUID workspaceId, String exitKind) {
            this.workspaceId = workspaceId;
            this.exitKind = exitKind;
        }

        public UUID getWorkspaceId() { return workspaceId; }
        public void setWorkspaceId(UUID workspaceId) { this.workspaceId = workspaceId; }

        public String getExitKind() { return exitKind; }
        public void setExitKind(String exitKind) { this.exitKind = exitKind; }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof ProxyWorkspacePolicyId that)) {
                return false;
            }
            return Objects.equals(workspaceId, that.workspaceId)
                    && Objects.equals(exitKind, that.exitKind);
        }

        @Override
        public int hashCode() {
            return Objects.hash(workspaceId, exitKind);
        }
    }
}
