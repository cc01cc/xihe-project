package com.cc01cc.p.xihe.cp.mcp;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * task-1504 (tool-and-mcp-design §7): one "turned off" entry for a workspace.
 *
 * <p>The instance registry is default-on, so a workspace stores only the names it closed; there is
 * no per-workspace copy of the catalog. {@code serverName} references
 * {@code mcp_instance_servers.name} (unique) with {@code ON DELETE CASCADE}, so deleting an instance
 * server removes the close-list row with it.</p>
 */
@Entity
@Table(name = "workspace_mcp_disabled")
public class WorkspaceMcpDisabled {

    @Id
    @Column(columnDefinition = "uuid")
    private UUID id;

    @Column(name = "workspace_id", nullable = false, columnDefinition = "uuid")
    private UUID workspaceId;

    @Column(name = "server_name", nullable = false, length = 255)
    private String serverName;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    public WorkspaceMcpDisabled() {}

    public WorkspaceMcpDisabled(UUID workspaceId, String serverName) {
        this.workspaceId = workspaceId;
        this.serverName = serverName;
    }

    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public UUID getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(UUID workspaceId) { this.workspaceId = workspaceId; }

    public String getServerName() { return serverName; }
    public void setServerName(String serverName) { this.serverName = serverName; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
