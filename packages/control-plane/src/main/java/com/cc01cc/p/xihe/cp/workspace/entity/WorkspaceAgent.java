package com.cc01cc.p.xihe.cp.workspace.entity;

import com.cc01cc.p.xihe.cp.policy.entity.PermissionSetStore;
import tools.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.time.Instant;

@Entity
@Table(name = "workspace_agents")
public class WorkspaceAgent {
    @EmbeddedId
    private WorkspaceAgentId id;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "permissions_snapshot", nullable = false, columnDefinition = "jsonb")
    private JsonNode permissionsSnapshot;
    @Column(name = "cap_source", nullable = false, length = 16)
    private String capSource = CAP_SOURCE_EXPLICIT;
    public static final String CAP_SOURCE_EXPLICIT = "explicit";
    public static final String CAP_SOURCE_BASELINE = "baseline";
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    public WorkspaceAgent() {}
    public WorkspaceAgent(String principalId, String workspaceId, JsonNode permissionsSnapshot) {
        this(principalId, workspaceId, permissionsSnapshot, CAP_SOURCE_EXPLICIT);
    }
    public WorkspaceAgent(String principalId, String workspaceId, JsonNode permissionsSnapshot,
                          String capSource) {
        this.id = new WorkspaceAgentId(principalId, workspaceId);
        this.permissionsSnapshot = permissionsSnapshot;
        this.capSource = capSource;
    }
    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }
    public WorkspaceAgentId getId() { return id; }
    public void setId(WorkspaceAgentId id) { this.id = id; }
    public JsonNode getPermissionsSnapshot() {
        PermissionSetStore store = PermissionSetStore.current();
        return store == null ? permissionsSnapshot : store.resolve(permissionsSnapshot);
    }
    public void setPermissionsSnapshot(JsonNode permissionsSnapshot) {
        PermissionSetStore store = PermissionSetStore.current();
        this.permissionsSnapshot = store == null ? permissionsSnapshot : store.store(permissionsSnapshot);
    }
    public String getCapSource() { return capSource; }
    public void setCapSource(String capSource) { this.capSource = capSource; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
