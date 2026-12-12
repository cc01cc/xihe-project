package com.cc01cc.p.xihe.cp.checkpoint.entity;

import com.cc01cc.p.xihe.cp.persistence.entity.UuidStringConverter;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "run_checkpoints", uniqueConstraints = {
        @UniqueConstraint(name = "uq_run_checkpoints_workspace_slice",
                columnNames = {"workspace_id", "slice_ref"}),
        @UniqueConstraint(name = "uq_run_checkpoints_workspace_root_source_run",
                columnNames = {"workspace_id", "root_id", "source_run_id"})
})
public class RunCheckpoint {
    public static final String STATE_CAPTURED = "captured";
    public static final String STATE_ABNORMAL_CAPTURED = "abnormal-captured";
    public static final String STATE_DEGRADED = "degraded";
    public static final String STATE_EXPIRED = "expired";
    public static final String REVERT_NONE = "none";
    public static final String REVERT_ROLLED_BACK = "rolled_back";
    public static final String REVERT_PARTIAL = "partial";
    public static final String REVERT_FAILED = "failed";
    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;
    @Column(name = "source_run_id", length = 36)
    @Convert(converter = UuidStringConverter.class)
    private String sourceRunId;
    @Column(name = "workspace_id", nullable = false, length = 36)
    @Convert(converter = UuidStringConverter.class)
    private String workspaceId;
    @Column(name = "root_id", nullable = false, length = 64)
    private String rootId;
    @Column(name = "source_session_id", length = 36)
    @Convert(converter = UuidStringConverter.class)
    private String sourceSessionId;
    @Column(name = "slice_ref", columnDefinition = "TEXT")
    private String sliceRef;
    @Column(name = "captured_at")
    private Instant capturedAt;
    @Column(name = "predecessor_ref", columnDefinition = "TEXT")
    private String predecessorRef;
    @Column(nullable = false, length = 32)
    private String state = STATE_CAPTURED;
    @Column(name = "changed_files", nullable = false, columnDefinition = "TEXT")
    private String changedFiles = "[]";
    @Column(name = "opaque_nested_repos", nullable = false, columnDefinition = "TEXT")
    private String opaqueNestedRepos = "[]";
    @Column(name = "unrollable_reason", length = 64)
    private String unrollableReason;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    @Column(name = "revert_state", nullable = false, length = 16)
    private String revertState = REVERT_NONE;
    @Column(name = "revert_ref", columnDefinition = "TEXT")
    private String revertRef;
    @Column(name = "revert_summary", columnDefinition = "TEXT")
    private String revertSummary;
    @Column(name = "reverted_at")
    private Instant revertedAt;
    @Column(name = "revert_attempt_count", nullable = false)
    private int revertAttemptCount;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    public RunCheckpoint() {}
    @PrePersist
    protected void onCreate() {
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
    public String getSourceRunId() { return sourceRunId; }
    public void setSourceRunId(String sourceRunId) { this.sourceRunId = sourceRunId; }
    public String getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }
    public String getRootId() { return rootId; }
    public void setRootId(String rootId) { this.rootId = rootId; }
    public String getSourceSessionId() { return sourceSessionId; }
    public void setSourceSessionId(String sourceSessionId) { this.sourceSessionId = sourceSessionId; }
    public String getSliceRef() { return sliceRef; }
    public void setSliceRef(String sliceRef) { this.sliceRef = sliceRef; }
    public Instant getCapturedAt() { return capturedAt; }
    public void setCapturedAt(Instant capturedAt) { this.capturedAt = capturedAt; }
    public String getPredecessorRef() { return predecessorRef; }
    public void setPredecessorRef(String predecessorRef) { this.predecessorRef = predecessorRef; }
    public String getState() { return state; }
    public void setState(String state) { this.state = state; }
    public String getChangedFiles() { return changedFiles; }
    public void setChangedFiles(String changedFiles) { this.changedFiles = changedFiles; }
    public String getOpaqueNestedRepos() { return opaqueNestedRepos; }
    public void setOpaqueNestedRepos(String opaqueNestedRepos) { this.opaqueNestedRepos = opaqueNestedRepos; }
    public String getUnrollableReason() { return unrollableReason; }
    public void setUnrollableReason(String unrollableReason) { this.unrollableReason = unrollableReason; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public String getRevertState() { return revertState; }
    public void setRevertState(String revertState) { this.revertState = revertState; }
    public String getRevertRef() { return revertRef; }
    public void setRevertRef(String revertRef) { this.revertRef = revertRef; }
    public String getRevertSummary() { return revertSummary; }
    public void setRevertSummary(String revertSummary) { this.revertSummary = revertSummary; }
    public Instant getRevertedAt() { return revertedAt; }
    public void setRevertedAt(Instant revertedAt) { this.revertedAt = revertedAt; }
    public int getRevertAttemptCount() { return revertAttemptCount; }
    public void setRevertAttemptCount(int revertAttemptCount) { this.revertAttemptCount = revertAttemptCount; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
