package com.cc01cc.p.xihe.cp.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * PLAN-0629 M1 (V99) + V107 + task-1916 (V267): one durable memory assertion.
 *
 * <p>{@code owner_kind} is the authoritative owner shape:</p>
 * <ul>
 *   <li>{@code user}: {@code user_id}, shared by every Agent that works for that user;</li>
 *   <li>{@code agent}: {@code principal_id}, private to the principal;</li>
 *   <li>{@code agent_user}: {@code principal_id + subject_user_id}, owned by both.</li>
 * </ul>
 * <p>Only the agent shapes are written by the current CP chain: each existing principal row maps to
 * {@code owner_kind=agent}, and the same principal still shares one memory set across every workspace.
 * The workspace remains the request's authorization/audit context and is never a storage column.</p>
 *
 * <p>{@code content_sha256} is written by {@code AgentMemoryService} from {@code AgentMemoryNormalizer};
 * no caller may supply it. {@code lifecycle_state} pairs mechanically with {@code origin}
 * (passive ⇔ candidate), {@code active} remains the only injectable state, and {@code pinned_by} can
 * only be {@code ui}/{@code cli}.</p>
 */
@Entity
@Table(name = "memories")
public class AgentMemory {

    /**
     * The three v1 write channels. There is deliberately no {@code auto} value (D29-24).
     *
     * <p>PLAN-0629 M1-5 (user ruling 2026-11-03): the {@code profile}/{@code fact} classification is
     * gone — V106 drops the column, so a memory row is just an assertion. The type vocabulary below is
     * kept <b>only</b> for the frozen model-config document ({@code memory.types}), which the
     * passive writer still consults; storage no longer has a type.</p>
     */
    public static final String ORIGIN_TOOL = "tool";
    public static final String ORIGIN_UI = "ui";
    public static final String ORIGIN_CLI = "cli";
    /** PLAN-0629 M1-6 (D29-26/27): the two system-side channels; they may only ever be candidates. */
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

    /** D29-33: bounded content (limits the injection surface and the token cost). */
    public static final int MAX_CONTENT_LENGTH = 8000;
    /** D29-19: the provenance reference (runId / userId / command digest). */
    public static final int MAX_SOURCE_REF_LENGTH = 256;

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

    /** Normalised content (single normalizer); the DDL enforces 1..8000 characters. */
    @Column(name = "content", nullable = false, columnDefinition = "TEXT")
    private String content;

    /** lowercase hex SHA-256 of the normalised content — server-computed, never from a client. */
    @Column(name = "content_sha256", nullable = false, length = 64)
    private String contentSha256;

    @Column(name = "origin", nullable = false, length = 32)
    private String origin;

    @Column(name = "source_ref", nullable = false, length = 256)
    private String sourceRef;

    @Column(name = "lifecycle_state", nullable = false, length = 16)
    private String lifecycleState = STATE_ACTIVE;

    @Column(name = "pinned", nullable = false)
    private boolean pinned;

    /** {@code ui} or {@code cli} only; null exactly when {@code pinned} is false (V99 CHECK). */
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

    /** Soft delete (B1 ruling): "forget" hides the row, audit keeps the trace. */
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

    /** A dedupe hit only refreshes {@code updated_at}; provenance stays at the original write. */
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

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }

    public Instant getDeletedAt() { return deletedAt; }
    public void setDeletedAt(Instant deletedAt) { this.deletedAt = deletedAt; }
}
