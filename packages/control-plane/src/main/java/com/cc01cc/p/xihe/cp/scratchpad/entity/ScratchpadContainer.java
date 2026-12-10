package com.cc01cc.p.xihe.cp.scratchpad.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * task-2205: one instance-scoped, owner-private scratchpad container.
 *
 * <p>The container carries ownership only. Independent notebooks inside it own title, body,
 * revision, timestamps and TTL.</p>
 */
@Entity
@Table(name = "scratchpad_containers")
public class ScratchpadContainer {

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "owner_principal_type", nullable = false, length = 24)
    private String ownerPrincipalType;

    @Column(name = "owner_principal_id", nullable = false, columnDefinition = "uuid")
    private UUID ownerPrincipalId;

    @Column(name = "home_scope", nullable = false, length = 16)
    private String homeScope = "instance";

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public ScratchpadContainer() {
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
    public void setOwnerPrincipalType(String value) { this.ownerPrincipalType = value; }
    public UUID getOwnerPrincipalId() { return ownerPrincipalId; }
    public void setOwnerPrincipalId(UUID value) { this.ownerPrincipalId = value; }
    public String getHomeScope() { return homeScope; }
    public void setHomeScope(String value) { this.homeScope = value; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant value) { this.createdAt = value; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant value) { this.updatedAt = value; }
}
