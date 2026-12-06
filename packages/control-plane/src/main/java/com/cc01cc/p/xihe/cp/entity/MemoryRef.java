package com.cc01cc.p.xihe.cp.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * task-1916 / task-2005: a structured provenance reference of one memory.
 *
 * <p>This entity exists so Hibernate's {@code ddl-auto=validate} sees the V267 table; it deliberately
 * models only storage. Memory-ref writes, lifecycle invalidation and export stay with their own task
 * slices (task-2006/2007/2008) — adding those semantics here would create a second, unreviewed path.</p>
 *
 * <p>{@code workspaceId}, {@code sessionId} and {@code runId} are provenance coordinates, not memory
 * ownership: memory itself is owned by {@code memories.owner_kind} and never partitioned by workspace.</p>
 */
@Entity
@Table(name = "memory_refs")
public class MemoryRef {

    /** Bounded vocabulary; extend only together with the DDL CHECK and a consumer. */
    public static final String REF_KIND_MESSAGE = "message";
    public static final String REF_KIND_SESSION = "session";
    public static final String REF_KIND_RUN = "run";
    public static final String REF_KIND_FILE = "file";
    public static final String REF_KIND_ARTIFACT = "artifact";
    public static final String REF_KIND_TOOL = "tool";
    public static final String REF_KIND_EVENT = "event";
    public static final String REF_KIND_OTHER = "other";

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "memory_id", nullable = false, columnDefinition = "uuid")
    private UUID memoryId;

    @Column(name = "ref_kind", nullable = false, length = 32)
    private String refKind;

    @Column(name = "ref_id", nullable = false, length = 256)
    private String refId;

    @Column(name = "workspace_id", columnDefinition = "uuid")
    private UUID workspaceId;

    @Column(name = "session_id", columnDefinition = "uuid")
    private UUID sessionId;

    @Column(name = "run_id", columnDefinition = "uuid")
    private UUID runId;

    @Column(name = "locator", length = 512)
    private String locator;

    @Column(name = "excerpt_hash", length = 64)
    private String excerptHash;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    public MemoryRef() {}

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

    public UUID getMemoryId() { return memoryId; }
    public void setMemoryId(UUID memoryId) { this.memoryId = memoryId; }

    public String getRefKind() { return refKind; }
    public void setRefKind(String refKind) { this.refKind = refKind; }

    public String getRefId() { return refId; }
    public void setRefId(String refId) { this.refId = refId; }

    public UUID getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(UUID workspaceId) { this.workspaceId = workspaceId; }

    public UUID getSessionId() { return sessionId; }
    public void setSessionId(UUID sessionId) { this.sessionId = sessionId; }

    public UUID getRunId() { return runId; }
    public void setRunId(UUID runId) { this.runId = runId; }

    public String getLocator() { return locator; }
    public void setLocator(String locator) { this.locator = locator; }

    public String getExcerptHash() { return excerptHash; }
    public void setExcerptHash(String excerptHash) { this.excerptHash = excerptHash; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
