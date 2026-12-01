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
 * task-1726 (D-1985): one Runtime IsolationSession terminal observed by CP.
 *
 * <p>The OS agent user is recorded as an opaque fact and is intentionally not
 * linked to any XH member. This row does not grant anything; Runtime owns the
 * sandbox lifecycle.</p>
 */
@Entity
@Table(name = "terminal_sandboxes")
public class TerminalSandbox {

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_UNKNOWN = "unknown";
    public static final String STATUS_RELEASED = "released";
    public static final String STATUS_ORPHANED = "orphaned";

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "invocation_id", nullable = false, unique = true, columnDefinition = "uuid")
    private UUID invocationId;

    @Column(name = "terminal_id", unique = true)
    private String terminalId;

    @Column(name = "sandbox_id")
    private String sandboxId;

    @Column(name = "ephemeral_workspace_path")
    private String ephemeralWorkspacePath;

    @Column(name = "run_id", nullable = false, unique = true, columnDefinition = "uuid")
    private UUID runId;

    @Column(name = "session_id", columnDefinition = "uuid")
    private UUID sessionId;

    @Column(name = "workspace_id", nullable = false, columnDefinition = "uuid")
    private UUID workspaceId;

    @Column(name = "user_id", nullable = false, columnDefinition = "uuid")
    private UUID userId;

    @Column(name = "agent_user_name")
    private String agentUserName;

    @Column(name = "agent_user_sid")
    private String agentUserSid;

    @Column(nullable = false, length = 16)
    private String status;

    @Column(name = "status_reason", length = 64)
    private String statusReason;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "failed_at")
    private Instant failedAt;

    @Column(name = "released_at")
    private Instant releasedAt;

    @Column(name = "release_reason", length = 64)
    private String releaseReason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public TerminalSandbox() {}

    @PrePersist
    protected void onCreate() {
        Instant now = Instant.now();
        createdAt = now;
        updatedAt = now;
        if (startedAt == null) {
            startedAt = now;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public UUID getInvocationId() { return invocationId; }
    public void setInvocationId(UUID invocationId) { this.invocationId = invocationId; }
    public String getTerminalId() { return terminalId; }
    public void setTerminalId(String terminalId) { this.terminalId = terminalId; }
    public String getSandboxId() { return sandboxId; }
    public void setSandboxId(String sandboxId) { this.sandboxId = sandboxId; }
    public String getEphemeralWorkspacePath() { return ephemeralWorkspacePath; }
    public void setEphemeralWorkspacePath(String ephemeralWorkspacePath) {
        this.ephemeralWorkspacePath = ephemeralWorkspacePath;
    }
    public UUID getRunId() { return runId; }
    public void setRunId(UUID runId) { this.runId = runId; }
    public UUID getSessionId() { return sessionId; }
    public void setSessionId(UUID sessionId) { this.sessionId = sessionId; }
    public UUID getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(UUID workspaceId) { this.workspaceId = workspaceId; }
    public UUID getUserId() { return userId; }
    public void setUserId(UUID userId) { this.userId = userId; }
    public String getAgentUserName() { return agentUserName; }
    public void setAgentUserName(String agentUserName) { this.agentUserName = agentUserName; }
    public String getAgentUserSid() { return agentUserSid; }
    public void setAgentUserSid(String agentUserSid) { this.agentUserSid = agentUserSid; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getStatusReason() { return statusReason; }
    public void setStatusReason(String statusReason) { this.statusReason = statusReason; }
    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }
    public Instant getFailedAt() { return failedAt; }
    public void setFailedAt(Instant failedAt) { this.failedAt = failedAt; }
    public Instant getReleasedAt() { return releasedAt; }
    public void setReleasedAt(Instant releasedAt) { this.releasedAt = releasedAt; }
    public String getReleaseReason() { return releaseReason; }
    public void setReleaseReason(String releaseReason) { this.releaseReason = releaseReason; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
