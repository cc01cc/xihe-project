package com.cc01cc.p.xihe.cp.scratchpad;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Entity
@Table(name = "scratchpad_notes")
public class ScratchpadNote {

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "owner_principal_type", nullable = false, length = 24)
    private String ownerPrincipalType;

    @Column(name = "owner_principal_id", nullable = false, columnDefinition = "uuid")
    private UUID ownerPrincipalId;

    @Column(name = "home_scope", nullable = false, length = 16)
    private String homeScope = "instance";

    @Column(name = "context_workspace_id", columnDefinition = "uuid")
    private UUID contextWorkspaceId;

    @Column(nullable = false, length = 16)
    private String scope = "private";

    @Column(nullable = false, length = 200)
    private String title;

    @Column(nullable = false, columnDefinition = "text")
    private String body;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private List<Map<String, String>> refs = List.of();

    @Column(nullable = false)
    private long revision;

    @Column(name = "ttl_days", nullable = false)
    private short ttlDays = 7;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected ScratchpadNote() {
    }

    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public String getOwnerPrincipalType() { return ownerPrincipalType; }
    public void setOwnerPrincipalType(String ownerPrincipalType) { this.ownerPrincipalType = ownerPrincipalType; }
    public UUID getOwnerPrincipalId() { return ownerPrincipalId; }
    public void setOwnerPrincipalId(UUID ownerPrincipalId) { this.ownerPrincipalId = ownerPrincipalId; }
    public String getHomeScope() { return homeScope; }
    public void setHomeScope(String homeScope) { this.homeScope = homeScope; }
    public UUID getContextWorkspaceId() { return contextWorkspaceId; }
    public void setContextWorkspaceId(UUID contextWorkspaceId) {
        this.contextWorkspaceId = contextWorkspaceId;
    }
    public String getScope() { return scope; }
    public void setScope(String scope) { this.scope = scope; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getBody() { return body; }
    public void setBody(String body) { this.body = body; }
    public List<Map<String, String>> getRefs() { return refs; }
    public void setRefs(List<Map<String, String>> refs) { this.refs = refs; }
    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }
    public short getTtlDays() { return ttlDays; }
    public void setTtlDays(short ttlDays) { this.ttlDays = ttlDays; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
