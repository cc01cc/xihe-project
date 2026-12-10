package com.cc01cc.p.xihe.cp.workspace.entity;

import com.cc01cc.p.xihe.cp.chat.entity.TeamTask;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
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
 * task-1649: a workspace-level authoritative task.
 *
 * <p>This entity is deliberately separate from {@link TeamTask}. TeamTask remains the session-tree
 * advisory board; this row is the durable workspace task record. Its lifecycle is CAS-guarded by
 * {@code revision}; {@code blocked} is derived from unfinished {@code blockedBy} rows and is never
 * persisted as a fourth status.</p>
 */
@Entity
@Table(name = "workspace_tasks")
public class WorkspaceTask {

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_IN_PROGRESS = "in_progress";
    public static final String STATUS_COMPLETED = "completed";
    public static final String STATUS_DELETED = "deleted";

    public static final String OWNER_KIND_HUMAN = "human";
    public static final String OWNER_KIND_AGENT = "agent";

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "workspace_id", nullable = false, columnDefinition = "uuid")
    private UUID workspaceId;

    @Column(name = "task_no", nullable = false)
    private long taskNo;

    @Column(nullable = false, length = 200)
    private String subject;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(name = "acceptance_criteria", columnDefinition = "TEXT")
    private String acceptanceCriteria;

    @Column(nullable = false, length = 16)
    private String status = STATUS_PENDING;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "blocked_by", nullable = false, columnDefinition = "jsonb")
    private JsonNode blockedBy = JsonNodeFactory.instance.arrayNode();

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private JsonNode refs = JsonNodeFactory.instance.arrayNode();

    @Column(name = "owner_kind", length = 16)
    private String ownerKind;

    @Column(name = "owner_principal_id", columnDefinition = "uuid")
    private UUID ownerPrincipalId;

    @Column(name = "owner_name", length = 128)
    private String ownerName;

    @Column(name = "created_by_user_id", nullable = false, columnDefinition = "uuid")
    private UUID createdByUserId;

    @Column(name = "completed_by_user_id", columnDefinition = "uuid")
    private UUID completedByUserId;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(nullable = false)
    private long revision;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected WorkspaceTask() {}

    public static WorkspaceTask create() {
        WorkspaceTask row = new WorkspaceTask();
        row.id = UUID.randomUUID();
        Instant now = Instant.now();
        row.createdAt = now;
        row.updatedAt = now;
        return row;
    }

    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (blockedBy == null) {
            blockedBy = JsonNodeFactory.instance.arrayNode();
        }
        if (refs == null) {
            refs = JsonNodeFactory.instance.arrayNode();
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
    public long getTaskNo() { return taskNo; }
    public void setTaskNo(long taskNo) { this.taskNo = taskNo; }
    public String getSubject() { return subject; }
    public void setSubject(String subject) { this.subject = subject; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getAcceptanceCriteria() { return acceptanceCriteria; }
    public void setAcceptanceCriteria(String acceptanceCriteria) {
        this.acceptanceCriteria = acceptanceCriteria;
    }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public JsonNode getBlockedBy() { return blockedBy; }
    public void setBlockedBy(JsonNode blockedBy) {
        this.blockedBy = blockedBy == null
                ? JsonNodeFactory.instance.arrayNode()
                : blockedBy.deepCopy();
    }
    public JsonNode getRefs() { return refs; }
    public void setRefs(JsonNode refs) {
        this.refs = refs == null ? JsonNodeFactory.instance.arrayNode() : refs.deepCopy();
    }
    public String getOwnerKind() { return ownerKind; }
    public void setOwnerKind(String ownerKind) { this.ownerKind = ownerKind; }
    public UUID getOwnerPrincipalId() { return ownerPrincipalId; }
    public void setOwnerPrincipalId(UUID ownerPrincipalId) {
        this.ownerPrincipalId = ownerPrincipalId;
    }
    public String getOwnerName() { return ownerName; }
    public void setOwnerName(String ownerName) { this.ownerName = ownerName; }
    public UUID getCreatedByUserId() { return createdByUserId; }
    public void setCreatedByUserId(UUID createdByUserId) {
        this.createdByUserId = createdByUserId;
    }
    public UUID getCompletedByUserId() { return completedByUserId; }
    public void setCompletedByUserId(UUID completedByUserId) {
        this.completedByUserId = completedByUserId;
    }
    public Instant getCompletedAt() { return completedAt; }
    public void setCompletedAt(Instant completedAt) { this.completedAt = completedAt; }
    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
