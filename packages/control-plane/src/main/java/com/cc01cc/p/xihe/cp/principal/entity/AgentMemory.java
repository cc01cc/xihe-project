package com.cc01cc.p.xihe.cp.principal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "memories")
public class AgentMemory {
    public static final String ORIGIN_TOOL = "tool";
    public static final String ORIGIN_UI = "ui";
    public static final String ORIGIN_CLI = "cli";
    public static final String ORIGIN_PASSIVE_SUMMARY = "passive.summary";
    public static final String ORIGIN_PASSIVE_JUDGE = "passive.judge";
    public static final List<String> V1_WRITE_ORIGINS = List.of(ORIGIN_TOOL, ORIGIN_UI, ORIGIN_CLI);
    public static final List<String> PASSIVE_WRITE_ORIGINS =
            List.of(ORIGIN_PASSIVE_SUMMARY, ORIGIN_PASSIVE_JUDGE);
    public static final String OWNER_KIND_USER = "user";
    public static final String OWNER_KIND_AGENT = "agent";
    public static final String OWNER_KIND_AGENT_USER = "agent_user";
    public static final String STATE_ACTIVE = "active";
    public static final String STATE_CANDIDATE = "candidate";
    public static final String STATE_STALE = "stale";
    public static final String STATE_SUPERSEDED = "superseded";
    public static final String STATE_INVALIDATED = "invalidated";
    public static final String MEMORY_KIND_GENERAL = "general";
    public static final String MEMORY_KIND_CREDENTIAL = "credential";
    public static final String MEMORY_KIND_PERMISSION = "permission";
    public static final String MEMORY_KIND_IDENTITY = "identity";
    public static final String MEMORY_KIND_PRIVATE_NOTE = "private_note";
    public static final List<String> MEMORY_KINDS = List.of(MEMORY_KIND_GENERAL,
            MEMORY_KIND_CREDENTIAL, MEMORY_KIND_PERMISSION, MEMORY_KIND_IDENTITY,
            MEMORY_KIND_PRIVATE_NOTE);
    public static final String DECAY_NONE = "none";
    public static final String DECAY_SLOW = "slow";
    public static final String DECAY_NORMAL = "normal";
    public static final String DECAY_FAST = "fast";
    public static final List<String> DECAY_CLASSES =
            List.of(DECAY_NONE, DECAY_SLOW, DECAY_NORMAL, DECAY_FAST);
    public static final int MAX_CONTENT_LENGTH = 8000;
    public static final int MAX_SOURCE_REF_LENGTH = 256;
    public static final int MAX_SLOT_KEY_LENGTH = 128;
    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;
    @Column(name = "owner_kind", nullable = false, length = 16)
    private String ownerKind = OWNER_KIND_AGENT;
    @Column(name = "user_id", columnDefinition = "uuid")
    private UUID userId;
    @Column(name = "principal_id", columnDefinition = "uuid")
    private UUID principalId;
    @Column(name = "subject_user_id", columnDefinition = "uuid")
    private UUID subjectUserId;
    @Column(name = "content", nullable = false, columnDefinition = "TEXT")
    private String content;
    @Column(name = "content_sha256", nullable = false, length = 64)
    private String contentSha256;
    @Column(name = "origin", nullable = false, length = 32)
    private String origin;
    @Column(name = "source_ref", nullable = false, length = 256)
    private String sourceRef;
    @Column(name = "slot_key", length = 128)
    private String slotKey;
    @Column(name = "lifecycle_state", nullable = false, length = 16)
    private String lifecycleState = STATE_ACTIVE;
    @Column(name = "pinned", nullable = false)
    private boolean pinned;
    @Column(name = "pinned_by", length = 16)
    private String pinnedBy;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    @Column(name = "importance", nullable = false)
    private Float importance = 0.5f;
    @Column(name = "confidence", nullable = false)
    private Float confidence = 0.5f;
    @Column(name = "conflict_group_id", columnDefinition = "uuid")
    private UUID conflictGroupId;
    @Column(name = "supersedes_memory_id", columnDefinition = "uuid")
    private UUID supersedesMemoryId;
    @Column(name = "token_budget")
    private Integer tokenBudget;
    @Column(name = "valid_from")
    private Instant validFrom;
    @Column(name = "valid_to")
    private Instant validTo;
    @Column(name = "expires_at")
    private Instant expiresAt;
    @Column(name = "decay_class", length = 16)
    private String decayClass;
    @Column(name = "last_accessed_at")
    private Instant lastAccessedAt;
    @Column(name = "access_count", nullable = false)
    private long accessCount;
    @Column(name = "memory_kind", nullable = false, length = 16)
    private String memoryKind = MEMORY_KIND_GENERAL;
    @Column(name = "injectable", nullable = false)
    private boolean injectable = true;
    @Column(name = "deleted_at")
    private Instant deletedAt;
    public AgentMemory() {}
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
    public String getOwnerKind() { return ownerKind; }
    public void setOwnerKind(String ownerKind) { this.ownerKind = ownerKind; }
    public UUID getUserId() { return userId; }
    public void setUserId(UUID userId) { this.userId = userId; }
    public UUID getPrincipalId() { return principalId; }
    public void setPrincipalId(UUID principalId) { this.principalId = principalId; }
    public UUID getSubjectUserId() { return subjectUserId; }
    public void setSubjectUserId(UUID subjectUserId) { this.subjectUserId = subjectUserId; }
    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }
    public String getContentSha256() { return contentSha256; }
    public void setContentSha256(String contentSha256) { this.contentSha256 = contentSha256; }
    public String getOrigin() { return origin; }
    public void setOrigin(String origin) { this.origin = origin; }
    public String getSourceRef() { return sourceRef; }
    public void setSourceRef(String sourceRef) { this.sourceRef = sourceRef; }
    public String getSlotKey() { return slotKey; }
    public void setSlotKey(String slotKey) { this.slotKey = slotKey; }
    public String getLifecycleState() { return lifecycleState; }
    public void setLifecycleState(String lifecycleState) { this.lifecycleState = lifecycleState; }
    public boolean isPinned() { return pinned; }
    public void setPinned(boolean pinned) { this.pinned = pinned; }
    public String getPinnedBy() { return pinnedBy; }
    public void setPinnedBy(String pinnedBy) { this.pinnedBy = pinnedBy; }
    public Float getImportance() { return importance; }
    public void setImportance(Float importance) { this.importance = importance; }
    public Float getConfidence() { return confidence; }
    public void setConfidence(Float confidence) { this.confidence = confidence; }
    public UUID getConflictGroupId() { return conflictGroupId; }
    public void setConflictGroupId(UUID conflictGroupId) { this.conflictGroupId = conflictGroupId; }
    public UUID getSupersedesMemoryId() { return supersedesMemoryId; }
    public void setSupersedesMemoryId(UUID supersedesMemoryId) { this.supersedesMemoryId = supersedesMemoryId; }
    public Integer getTokenBudget() { return tokenBudget; }
    public void setTokenBudget(Integer tokenBudget) { this.tokenBudget = tokenBudget; }
    public Instant getValidFrom() { return validFrom; }
    public void setValidFrom(Instant validFrom) { this.validFrom = validFrom; }
    public Instant getValidTo() { return validTo; }
    public void setValidTo(Instant validTo) { this.validTo = validTo; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }
    public String getDecayClass() { return decayClass; }
    public void setDecayClass(String decayClass) { this.decayClass = decayClass; }
    public Instant getLastAccessedAt() { return lastAccessedAt; }
    public void setLastAccessedAt(Instant lastAccessedAt) { this.lastAccessedAt = lastAccessedAt; }
    public long getAccessCount() { return accessCount; }
    public void setAccessCount(long accessCount) { this.accessCount = accessCount; }
    public String getMemoryKind() { return memoryKind; }
    public void setMemoryKind(String memoryKind) { this.memoryKind = memoryKind; }
    public boolean isInjectable() { return injectable; }
    public void setInjectable(boolean injectable) { this.injectable = injectable; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
    public Instant getDeletedAt() { return deletedAt; }
    public void setDeletedAt(Instant deletedAt) { this.deletedAt = deletedAt; }
}
