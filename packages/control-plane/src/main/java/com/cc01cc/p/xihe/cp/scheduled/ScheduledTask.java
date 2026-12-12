package com.cc01cc.p.xihe.cp.scheduled;

import tools.jackson.databind.JsonNode;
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

@Entity
@Table(name = "scheduled_tasks")
public class ScheduledTask {
    public static final String TRIGGER_DELAY_ONCE = "delay_once";
    public static final String TRIGGER_CRON = "cron";
    public static final String TARGET_SESSION_WAKEUP = "session_wakeup";
    public static final String TARGET_JOB_DISPATCH = "job_dispatch";
    public static final String STATUS_SCHEDULED = "scheduled";
    public static final String STATUS_FIRING = "firing";
    public static final String STATUS_MISSED = "missed";
    public static final String STATUS_EXPIRED = "expired";
    public static final String STATUS_CANCELLED = "cancelled";
    public static final String STATUS_COMPLETED = "completed";
    public static final String REASON_TARGET_GONE = "target_gone";
    public static final String REASON_DISPATCH_FAILED = "dispatch_failed";
    public static final String REASON_OVERDUE_GRACE = "overdue_grace";
    public static final String TRIGGER_INTERVAL = "interval";
    public static final String TARGET_PARTICIPANT_WAKE = "participant_wake";
    public static final String TARGET_CALENDAR_REMINDER = "calendar_reminder";
    public static final String ORIGIN_USER = "user";
    public static final String ORIGIN_SYSTEM = "system";
    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;
    @Column(name = "workspace_id", nullable = false, columnDefinition = "uuid")
    private UUID workspaceId;
    @Column(name = "user_id", nullable = false, columnDefinition = "uuid")
    private UUID userId;
    @Column(name = "agent_principal_id", columnDefinition = "uuid")
    private UUID agentPrincipalId;
    @Column(name = "trigger_kind", nullable = false, length = 16)
    private String triggerKind;
    @Column(name = "origin", nullable = false, length = 16)
    private String origin = ORIGIN_USER;
    @Column(name = "cron_expr", length = 120)
    private String cronExpr;
    @Column(name = "interval_seconds")
    private Integer intervalSeconds;
    @Column(nullable = false, length = 64)
    private String timezone;
    @Column(name = "target_kind", nullable = false, length = 24)
    private String targetKind;
    @Column(name = "target_session_id", columnDefinition = "uuid")
    private UUID targetSessionId;
    @Column(columnDefinition = "TEXT")
    private String prompt;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", columnDefinition = "jsonb")
    private JsonNode payload;
    @Column(nullable = false, length = 16)
    private String status = STATUS_SCHEDULED;
    @Column(nullable = false)
    private boolean enabled = true;
    @Column(name = "next_fire_at")
    private Instant nextFireAt;
    @Column(name = "expires_at")
    private Instant expiresAt;
    @Column(name = "missed_count", nullable = false)
    private int missedCount;
    @Column(name = "last_missed_at")
    private Instant lastMissedAt;
    @Column(name = "missed_reason", length = 64)
    private String missedReason;
    @Column(name = "last_run_id", columnDefinition = "uuid")
    private UUID lastRunId;
    @Column(name = "cancel_reason", length = 64)
    private String cancelReason;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    protected ScheduledTask() {}
    public static ScheduledTask create() {
        return new ScheduledTask();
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
    public Integer getIntervalSeconds() { return intervalSeconds; }
    public void setIntervalSeconds(Integer intervalSeconds) { this.intervalSeconds = intervalSeconds; }
    public String getOrigin() { return origin; }
    public void setOrigin(String origin) { this.origin = origin; }
    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public UUID getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(UUID workspaceId) { this.workspaceId = workspaceId; }
    public UUID getUserId() { return userId; }
    public void setUserId(UUID userId) { this.userId = userId; }
    public UUID getAgentPrincipalId() { return agentPrincipalId; }
    public void setAgentPrincipalId(UUID agentPrincipalId) { this.agentPrincipalId = agentPrincipalId; }
    public String getTriggerKind() { return triggerKind; }
    public void setTriggerKind(String triggerKind) { this.triggerKind = triggerKind; }
    public String getCronExpr() { return cronExpr; }
    public void setCronExpr(String cronExpr) { this.cronExpr = cronExpr; }
    public String getTimezone() { return timezone; }
    public void setTimezone(String timezone) { this.timezone = timezone; }
    public String getTargetKind() { return targetKind; }
    public void setTargetKind(String targetKind) { this.targetKind = targetKind; }
    public UUID getTargetSessionId() { return targetSessionId; }
    public void setTargetSessionId(UUID targetSessionId) { this.targetSessionId = targetSessionId; }
    public String getPrompt() { return prompt; }
    public void setPrompt(String prompt) { this.prompt = prompt; }
    public JsonNode getPayload() { return payload; }
    public void setPayload(JsonNode payload) { this.payload = payload; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public Instant getNextFireAt() { return nextFireAt; }
    public void setNextFireAt(Instant nextFireAt) { this.nextFireAt = nextFireAt; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }
    public int getMissedCount() { return missedCount; }
    public void setMissedCount(int missedCount) { this.missedCount = missedCount; }
    public Instant getLastMissedAt() { return lastMissedAt; }
    public void setLastMissedAt(Instant lastMissedAt) { this.lastMissedAt = lastMissedAt; }
    public String getMissedReason() { return missedReason; }
    public void setMissedReason(String missedReason) { this.missedReason = missedReason; }
    public UUID getLastRunId() { return lastRunId; }
    public void setLastRunId(UUID lastRunId) { this.lastRunId = lastRunId; }
    public String getCancelReason() { return cancelReason; }
    public void setCancelReason(String cancelReason) { this.cancelReason = cancelReason; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
