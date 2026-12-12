package com.cc01cc.p.xihe.cp.skill;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "skill_bindings")
public class SkillBinding {
    public static final String SUBJECT_USER = "user";
    public static final String SUBJECT_AGENT_PRINCIPAL = "agent_principal";
    public static final List<String> SUBJECT_TYPES = List.of(SUBJECT_USER, SUBJECT_AGENT_PRINCIPAL);
    public static final String SCOPE_INSTANCE = "instance";
    public static final String SCOPE_WORKSPACE = "workspace";
    public static final List<String> SCOPE_TYPES = List.of(SCOPE_INSTANCE, SCOPE_WORKSPACE);
    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;
    @Column(name = "skill_id", nullable = false, columnDefinition = "uuid")
    private UUID skillId;
    @Column(name = "subject_type", nullable = false, length = 24)
    private String subjectType;
    @Column(name = "subject_id", nullable = false, columnDefinition = "uuid")
    private UUID subjectId;
    @Column(name = "scope_type", nullable = false, length = 16)
    private String scopeType;
    @Column(name = "scope_id", columnDefinition = "uuid")
    private UUID scopeId;
    @Column(name = "created_by_user_id", nullable = false, columnDefinition = "uuid")
    private UUID createdByUserId;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    public SkillBinding() {}
    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }
    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public UUID getSkillId() { return skillId; }
    public void setSkillId(UUID skillId) { this.skillId = skillId; }
    public String getSubjectType() { return subjectType; }
    public void setSubjectType(String subjectType) { this.subjectType = subjectType; }
    public UUID getSubjectId() { return subjectId; }
    public void setSubjectId(UUID subjectId) { this.subjectId = subjectId; }
    public String getScopeType() { return scopeType; }
    public void setScopeType(String scopeType) { this.scopeType = scopeType; }
    public UUID getScopeId() { return scopeId; }
    public void setScopeId(UUID scopeId) { this.scopeId = scopeId; }
    public UUID getCreatedByUserId() { return createdByUserId; }
    public void setCreatedByUserId(UUID createdByUserId) { this.createdByUserId = createdByUserId; }
    public Instant getCreatedAt() { return createdAt; }
}
