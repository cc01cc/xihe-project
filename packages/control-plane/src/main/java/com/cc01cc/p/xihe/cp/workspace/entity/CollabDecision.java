package com.cc01cc.p.xihe.cp.workspace.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * task-1652: a product decision record. It is deliberately not {@code judge_decisions}: that table
 * is a per-judge-call audit row, while this row is a reusable, project-level fact.
 *
 * <p>Stored status is only {@code proposed/effective/voided}. {@code superseded} is derived on
 * read from an <em>effective</em> row whose {@code replaces[]} names this id; the old row is never
 * mutated. A superseding decision is written as a new row that declares whom it replaces.</p>
 */
@Entity
@Table(name = "collab_decisions")
public class CollabDecision {

    public static final String STATUS_PROPOSED = "proposed";
    public static final String STATUS_EFFECTIVE = "effective";
    public static final String STATUS_VOIDED = "voided";
    public static final String STATUS_SUPERSEDED = "superseded";

    public static final String VISIBILITY_PRIVATE = "private";
    public static final String VISIBILITY_WORKSPACE = "workspace";

    public static final String ACTOR_HUMAN = "human";
    public static final String ACTOR_AGENT = "agent";

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "workspace_id", nullable = false, columnDefinition = "uuid")
    private UUID workspaceId;

    /** A free-form project-line label, never an entity or FK. */
    @Column(name = "project_key", length = 80)
    private String projectKey;

    @Column(name = "title", nullable = false, length = 200)
    private String title;

    @Column(name = "summary", nullable = false, columnDefinition = "text")
    private String summary;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "visibility", nullable = false, length = 16)
    private String visibility;

    @Column(name = "decided_by", columnDefinition = "uuid")
    private UUID decidedBy;

    @Column(name = "decided_by_type", length = 16)
    private String decidedByType;

    @Column(name = "decided_at")
    private Instant decidedAt;

    /** JSON array of decision ids this new decision replaces (effective only). */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "replaces", nullable = false, columnDefinition = "jsonb")
    private String replaces = "[]";

    @Column(name = "revisit_when")
    private Instant revisitWhen;

    @Column(name = "defer_until")
    private Instant deferUntil;

    /** JSON array of {@code {"type","id"}} references. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "refs", nullable = false, columnDefinition = "jsonb")
    private String refs = "[]";

    /** JSON array of evidence strings (source, command, pointer). */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "evidence", nullable = false, columnDefinition = "jsonb")
    private String evidence = "[]";

    /** JSON array of rejected alternatives, each including its reason. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "options_considered", nullable = false, columnDefinition = "jsonb")
    private String optionsConsidered = "[]";

    @Column(name = "created_by", nullable = false, columnDefinition = "uuid")
    private UUID createdBy;

    @Column(name = "created_by_type", nullable = false, length = 16)
    private String createdByType;

    @Column(name = "void_reason", columnDefinition = "text")
    private String voidReason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public CollabDecision() {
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
        updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public UUID getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(UUID workspaceId) { this.workspaceId = workspaceId; }

    public String getProjectKey() { return projectKey; }
    public void setProjectKey(String projectKey) { this.projectKey = projectKey; }

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }

    public String getSummary() { return summary; }
    public void setSummary(String summary) { this.summary = summary; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getVisibility() { return visibility; }
    public void setVisibility(String visibility) { this.visibility = visibility; }

    public UUID getDecidedBy() { return decidedBy; }
    public void setDecidedBy(UUID decidedBy) { this.decidedBy = decidedBy; }

    public String getDecidedByType() { return decidedByType; }
    public void setDecidedByType(String decidedByType) { this.decidedByType = decidedByType; }

    public Instant getDecidedAt() { return decidedAt; }
    public void setDecidedAt(Instant decidedAt) { this.decidedAt = decidedAt; }

    public String getReplaces() { return replaces; }
    public void setReplaces(String replaces) { this.replaces = replaces; }

    public Instant getRevisitWhen() { return revisitWhen; }
    public void setRevisitWhen(Instant revisitWhen) { this.revisitWhen = revisitWhen; }

    public Instant getDeferUntil() { return deferUntil; }
    public void setDeferUntil(Instant deferUntil) { this.deferUntil = deferUntil; }

    public String getRefs() { return refs; }
    public void setRefs(String refs) { this.refs = refs; }

    public String getEvidence() { return evidence; }
    public void setEvidence(String evidence) { this.evidence = evidence; }

    public String getOptionsConsidered() { return optionsConsidered; }
    public void setOptionsConsidered(String optionsConsidered) { this.optionsConsidered = optionsConsidered; }

    public UUID getCreatedBy() { return createdBy; }
    public void setCreatedBy(UUID createdBy) { this.createdBy = createdBy; }

    public String getCreatedByType() { return createdByType; }
    public void setCreatedByType(String createdByType) { this.createdByType = createdByType; }

    public String getVoidReason() { return voidReason; }
    public void setVoidReason(String voidReason) { this.voidReason = voidReason; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
