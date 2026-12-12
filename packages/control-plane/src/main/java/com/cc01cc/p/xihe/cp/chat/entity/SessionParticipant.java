package com.cc01cc.p.xihe.cp.chat.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "session_participants")
public class SessionParticipant {
    public static final String KIND_HUMAN = "HUMAN";
    public static final String KIND_AGENT = "AGENT";
    public static final String ROLE_MEMBER = "MEMBER";
    public static final String ROLE_GUARD = "GUARD";
    public static final String WAKE_ALL_MESSAGES = "ALL_MESSAGES";
    public static final String WAKE_MENTION = "MENTION";
    public static final String WAKE_SCHEDULE = "SCHEDULE";
    public static final String RESPOND_ALWAYS = "ALWAYS";
    public static final String RESPOND_WHEN_MENTIONED = "WHEN_MENTIONED";
    public static final String RESPOND_JUDGE = "JUDGE";
    public static final String RESPOND_MUTED = "MUTED";
    public static String defaultRespondPolicy(String role) {
        return ROLE_GUARD.equals(role) ? RESPOND_MUTED : RESPOND_WHEN_MENTIONED;
    }
    public static String defaultRespondPolicy(String role, boolean deliveryTo) {
        if (ROLE_GUARD.equals(role)) {
            return RESPOND_MUTED;
        }
        return deliveryTo ? RESPOND_ALWAYS : defaultRespondPolicy(role);
    }
    public static final String DELIVERY_TO = "to";
    @Id
    private UUID id;
    @Column(name = "session_id", nullable = false, updatable = false)
    private UUID sessionId;
    @Column(name = "principal_kind", nullable = false, updatable = false)
    private String principalKind;
    @Column(name = "principal_id", nullable = false, updatable = false)
    private UUID principalId;
    @Column(name = "role", nullable = false)
    private String role;
    @Column(name = "order_index", nullable = false, updatable = false)
    private Integer orderIndex;
    @Column(name = "wake_policy", nullable = false)
    private String wakePolicy;
    @Column(name = "respond_policy", nullable = false)
    private String respondPolicy;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @jakarta.persistence.Column(name = "wake_config", columnDefinition = "jsonb")
    private tools.jackson.databind.JsonNode wakeConfig;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.ARRAY)
    @jakarta.persistence.Column(name = "delivery_defaults", columnDefinition = "text array")
    private String[] deliveryDefaults;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.ARRAY)
    @jakarta.persistence.Column(name = "session_permission", columnDefinition = "text array")
    private String[] sessionPermission;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    @Column(name = "disabled_at")
    private Instant disabledAt;
    public SessionParticipant() {}
    public SessionParticipant(UUID sessionId, String principalKind, UUID principalId, String role,
                              Integer orderIndex, String wakePolicy, String respondPolicy) {
        this.id = UUID.randomUUID();
        this.sessionId = sessionId;
        this.principalKind = principalKind;
        this.principalId = principalId;
        this.role = role;
        this.orderIndex = orderIndex;
        this.wakePolicy = wakePolicy;
        this.respondPolicy = respondPolicy;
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
    public boolean hasDefaultTo() {
        if (deliveryDefaults == null) {
            return false;
        }
        for (String value : deliveryDefaults) {
            if (DELIVERY_TO.equals(value)) {
                return true;
            }
        }
        return false;
    }
    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public UUID getSessionId() { return sessionId; }
    public void setSessionId(UUID sessionId) { this.sessionId = sessionId; }
    public String getPrincipalKind() { return principalKind; }
    public void setPrincipalKind(String principalKind) { this.principalKind = principalKind; }
    public UUID getPrincipalId() { return principalId; }
    public void setPrincipalId(UUID principalId) { this.principalId = principalId; }
    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }
    public Integer getOrderIndex() { return orderIndex; }
    public void setOrderIndex(Integer orderIndex) { this.orderIndex = orderIndex; }
    public String getWakePolicy() { return wakePolicy; }
    public void setWakePolicy(String wakePolicy) { this.wakePolicy = wakePolicy; }
    public String getRespondPolicy() { return respondPolicy; }
    public tools.jackson.databind.JsonNode getWakeConfig() { return wakeConfig; }
    public void setWakeConfig(tools.jackson.databind.JsonNode wakeConfig) { this.wakeConfig = wakeConfig; }
    public String[] getDeliveryDefaults() { return deliveryDefaults; }
    public void setDeliveryDefaults(String[] deliveryDefaults) { this.deliveryDefaults = deliveryDefaults; }
    public String[] getSessionPermission() { return sessionPermission; }
    public void setSessionPermission(String[] sessionPermission) {
        this.sessionPermission = sessionPermission == null ? null : sessionPermission.clone();
    }
    public void setRespondPolicy(String respondPolicy) { this.respondPolicy = respondPolicy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getDisabledAt() { return disabledAt; }
    public void setDisabledAt(Instant disabledAt) { this.disabledAt = disabledAt; }
}
