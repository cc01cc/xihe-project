package com.cc01cc.p.xihe.cp.principal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * task-1916 / task-2005: a structured provenance reference of one memory.
 *
 * <p>This class owns the storage shape and the bounded vocabulary. The write side lives in
 * {@code MemoryWriteService} (task-2006); lifecycle invalidation and export stay with their own task
 * slices (task-2007/2008). Keeping the check here means every caller — current or future — sees the
 * same limits before the database CHECK decides, and the entity does not grow a second write path.</p>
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
    public static final List<String> REF_KINDS = List.of(REF_KIND_MESSAGE, REF_KIND_SESSION,
            REF_KIND_RUN, REF_KIND_FILE, REF_KIND_ARTIFACT, REF_KIND_TOOL, REF_KIND_EVENT,
            REF_KIND_OTHER);

    /** The DDL bounds; mirrored here so a caller fails before it reaches PostgreSQL. */
    public static final int MAX_REF_KIND_LENGTH = 32;
    public static final int MAX_REF_ID_LENGTH = 256;
    public static final int MAX_LOCATOR_LENGTH = 512;
    public static final int EXCERPT_HASH_LENGTH = 64;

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
