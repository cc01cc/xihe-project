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

    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_RELEASED = "released";

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "terminal_id", nullable = false, unique = true)
    private String terminalId;

    @Column(name = "sandbox_id", nullable = false)
    private String sandboxId;

    @Column(name = "ephemeral_workspace_path", nullable = false)
    private String ephemeralWorkspacePath;

    @Column(name = "run_id", columnDefinition = "uuid")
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

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "released_at")
    private Instant releasedAt;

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
    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }
    public Instant getReleasedAt() { return releasedAt; }
    public void setReleasedAt(Instant releasedAt) { this.releasedAt = releasedAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
