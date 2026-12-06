package com.cc01cc.p.xihe.cp.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * D-2006/task-2010: one private temporary Markdown notebook per owner principal.
 *
 * <p>The row is instance-scoped and the owner principal is the only visibility boundary;
 * workspace stays a nullable context label, never an ownership key. Content is untrusted
 * working material: it is never auto-injected into context and never promoted to memory.</p>
 */
@Entity
@Table(name = "scratchpad_notebooks")
public class ScratchpadNotebook {

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "owner_principal_type", nullable = false, length = 24)
    private String ownerPrincipalType;

    @Column(name = "owner_principal_id", nullable = false, columnDefinition = "uuid")
    private UUID ownerPrincipalId;

    @Column(name = "home_scope", nullable = false, length = 16)
    private String homeScope = "instance";

    @Column(name = "body_markdown", nullable = false, columnDefinition = "text")
    private String bodyMarkdown = "";

    @Column(nullable = false)
    private long revision;

    @Column(name = "last_op_key", length = 128)
    private String lastOpKey;

    @Column(name = "last_op_hash", length = 64)
    private String lastOpHash;

    @Column(name = "ttl_days", nullable = false)
    private short ttlDays = 7;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    /** Soft delete: cleared or expired notebooks stay inside the recovery window. */
    @Column(name = "deleted_at")
    private Instant deletedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public ScratchpadNotebook() {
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
    public String getBodyMarkdown() { return bodyMarkdown; }
    public void setBodyMarkdown(String value) { this.bodyMarkdown = value; }
    public long getRevision() { return revision; }
    public void setRevision(long value) { this.revision = value; }
    public String getLastOpKey() { return lastOpKey; }
    public void setLastOpKey(String value) { this.lastOpKey = value; }
    public String getLastOpHash() { return lastOpHash; }
    public void setLastOpHash(String value) { this.lastOpHash = value; }
    public short getTtlDays() { return ttlDays; }
    public void setTtlDays(short value) { this.ttlDays = value; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant value) { this.expiresAt = value; }
    public Instant getDeletedAt() { return deletedAt; }
    public void setDeletedAt(Instant value) { this.deletedAt = value; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant value) { this.createdAt = value; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant value) { this.updatedAt = value; }

    /** A readable notebook is unexpired and not soft-deleted. */
    public boolean isReadable(Instant now) {
        return deletedAt == null && expiresAt.isAfter(now);
    }
}
