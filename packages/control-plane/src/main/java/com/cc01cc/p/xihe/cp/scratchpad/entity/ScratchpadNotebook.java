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
 * task-2205: one independent temporary text unit inside a {@link ScratchpadContainer}.
 *
 * <p>Title, body, revision, TTL and timestamps belong to the notebook, not the container.
 * Archived rows stay in place for recovery; no path hard-deletes the content.</p>
 */
@Entity
@Table(name = "scratchpad_notebooks")
public class ScratchpadNotebook {

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "container_id", nullable = false, columnDefinition = "uuid")
    private UUID containerId;

    @Column(name = "title", nullable = false, length = 200)
    private String title;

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

    @Column(name = "archived_at")
    private Instant archivedAt;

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
    public UUID getContainerId() { return containerId; }
    public void setContainerId(UUID value) { this.containerId = value; }
    public String getTitle() { return title; }
    public void setTitle(String value) { this.title = value; }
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
    public Instant getArchivedAt() { return archivedAt; }
    public void setArchivedAt(Instant value) { this.archivedAt = value; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant value) { this.createdAt = value; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant value) { this.updatedAt = value; }

    /** A readable notebook is neither archived nor past its TTL. */
    public boolean isReadable(Instant now) {
        return archivedAt == null && expiresAt.isAfter(now);
    }
}
