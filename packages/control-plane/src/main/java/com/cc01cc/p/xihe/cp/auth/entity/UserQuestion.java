package com.cc01cc.p.xihe.cp.auth.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "user_questions")
public class UserQuestion {
    public static final String STATE_PENDING = "pending";
    public static final String STATE_ANSWERED = "answered";
    public static final String STATE_EXPIRED = "expired";
    public static final String STATE_CANCELLED = "cancelled";
    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;
    @Column(name = "session_id", nullable = false, updatable = false)
    private UUID sessionId;
    @Column(name = "run_id", nullable = false, updatable = false)
    private UUID runId;
    @Column(name = "asked_by_participant_id", updatable = false)
    private UUID askedByParticipantId;
    @Column(name = "addressee_user_id", nullable = false, updatable = false)
    private UUID addresseeUserId;
    @Column(name = "prompt", nullable = false, columnDefinition = "TEXT")
    private String prompt;
    @Column(name = "state", nullable = false, columnDefinition = "TEXT")
    private String state;
    @Column(name = "expires_at")
    private Instant expiresAt;
    @Column(name = "answer", columnDefinition = "TEXT")
    private String answer;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    @Column(name = "first_delivered_at")
    private Instant firstDeliveredAt;
    @Column(name = "settled_at")
    private Instant settledAt;
    public UserQuestion() {}
    public UserQuestion(UUID sessionId, UUID runId, UUID askedByParticipantId, UUID addresseeUserId,
                        String prompt, Instant expiresAt) {
        this.sessionId = sessionId;
        this.runId = runId;
        this.askedByParticipantId = askedByParticipantId;
        this.addresseeUserId = addresseeUserId;
        this.prompt = prompt;
        this.state = STATE_PENDING;
        this.expiresAt = expiresAt;
    }
    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }
    public boolean isPending() {
        return STATE_PENDING.equals(state);
    }
    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public UUID getSessionId() { return sessionId; }
    public void setSessionId(UUID sessionId) { this.sessionId = sessionId; }
    public UUID getRunId() { return runId; }
    public void setRunId(UUID runId) { this.runId = runId; }
    public UUID getAskedByParticipantId() { return askedByParticipantId; }
    public void setAskedByParticipantId(UUID askedByParticipantId) {
        this.askedByParticipantId = askedByParticipantId;
    }
    public UUID getAddresseeUserId() { return addresseeUserId; }
    public void setAddresseeUserId(UUID addresseeUserId) { this.addresseeUserId = addresseeUserId; }
    public String getPrompt() { return prompt; }
    public void setPrompt(String prompt) { this.prompt = prompt; }
    public String getState() { return state; }
    public void setState(String state) { this.state = state; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }
    public String getAnswer() { return answer; }
    public void setAnswer(String answer) { this.answer = answer; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getFirstDeliveredAt() { return firstDeliveredAt; }
    public void setFirstDeliveredAt(Instant firstDeliveredAt) {
        this.firstDeliveredAt = firstDeliveredAt;
    }
    public Instant getSettledAt() { return settledAt; }
    public void setSettledAt(Instant settledAt) { this.settledAt = settledAt; }
}
