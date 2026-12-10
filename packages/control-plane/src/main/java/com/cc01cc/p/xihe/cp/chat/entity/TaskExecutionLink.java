package com.cc01cc.p.xihe.cp.chat.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * task-1649: one execution slice attached to a workspace task.
 *
 * <p>A task may have many links; a link may name a Session, a ChatRun, an Agent principal, or a
 * combination. Retiring a link is a soft operation so a task survives session/run cleanup.</p>
 */
@Entity
@Table(name = "task_execution_links")
public class TaskExecutionLink {

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "task_id", nullable = false, columnDefinition = "uuid")
    private UUID taskId;

    @Column(name = "workspace_id", nullable = false, columnDefinition = "uuid")
    private UUID workspaceId;

    @Column(name = "session_id", columnDefinition = "uuid")
    private UUID sessionId;

    @Column(name = "run_id", columnDefinition = "uuid")
    private UUID runId;

    @Column(name = "agent_principal_id", columnDefinition = "uuid")
    private UUID agentPrincipalId;

    @Column(name = "retired_at")
    private Instant retiredAt;

    @Column(name = "retired_by_user_id", columnDefinition = "uuid")
    private UUID retiredByUserId;

    @Column(name = "created_by_user_id", nullable = false, columnDefinition = "uuid")
    private UUID createdByUserId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected TaskExecutionLink() {}

    public static TaskExecutionLink create() {
        TaskExecutionLink row = new TaskExecutionLink();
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
    public UUID getTaskId() { return taskId; }
    public void setTaskId(UUID taskId) { this.taskId = taskId; }
    public UUID getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(UUID workspaceId) { this.workspaceId = workspaceId; }
    public UUID getSessionId() { return sessionId; }
    public void setSessionId(UUID sessionId) { this.sessionId = sessionId; }
    public UUID getRunId() { return runId; }
    public void setRunId(UUID runId) { this.runId = runId; }
    public UUID getAgentPrincipalId() { return agentPrincipalId; }
    public void setAgentPrincipalId(UUID agentPrincipalId) {
        this.agentPrincipalId = agentPrincipalId;
    }
    public Instant getRetiredAt() { return retiredAt; }
    public void setRetiredAt(Instant retiredAt) { this.retiredAt = retiredAt; }
    public UUID getRetiredByUserId() { return retiredByUserId; }
    public void setRetiredByUserId(UUID retiredByUserId) {
        this.retiredByUserId = retiredByUserId;
    }
    public UUID getCreatedByUserId() { return createdByUserId; }
    public void setCreatedByUserId(UUID createdByUserId) {
        this.createdByUserId = createdByUserId;
    }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
