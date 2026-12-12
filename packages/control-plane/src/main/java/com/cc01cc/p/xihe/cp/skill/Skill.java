package com.cc01cc.p.xihe.cp.skill;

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
@Table(name = "skills")
public class Skill {
    public static final String DEFINITION_SCOPE_INSTANCE = "instance";
    public static final String DEFINITION_SCOPE_WORKSPACE = "workspace";
    public static final String DEFINITION_SCOPE_USER = "user";
    public static final int MAX_NAME_LENGTH = 64;
    public static final int MAX_DESCRIPTION_LENGTH = 1024;
    public static final int MAX_BODY_BYTES = 262_144;
    public static final int OVERSIZE_TOKENS = 5000;
    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;
    @Column(name = "name", nullable = false, columnDefinition = "TEXT")
    private String name;
    @Column(name = "definition_scope_type", nullable = false, length = 16)
    private String definitionScopeType;
    @Column(name = "definition_scope_id", columnDefinition = "uuid")
    private UUID definitionScopeId;
    @Column(name = "definition_scope_user_id", columnDefinition = "uuid")
    private UUID definitionScopeUserId;
    @Column(name = "description", nullable = false, columnDefinition = "TEXT")
    private String description;
    @Column(name = "body", nullable = false, columnDefinition = "TEXT")
    private String body;
    @Column(name = "body_tokens_est", nullable = false)
    private int bodyTokensEst;
    @Column(name = "oversize", nullable = false)
    private boolean oversize;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "attachments", nullable = false, columnDefinition = "jsonb")
    private JsonNode attachments;
    @Column(name = "trusted", nullable = false)
    private boolean trusted;
    @Column(name = "source_path", nullable = false, columnDefinition = "TEXT")
    private String sourcePath;
    @Column(name = "content_hash", nullable = false, length = 64)
    private String contentHash;
    @Column(name = "version", nullable = false)
    private int version = 1;
    @Column(name = "created_by_user_id", nullable = false, columnDefinition = "uuid")
    private UUID createdByUserId;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    public Skill() {}
    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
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
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getDefinitionScopeType() { return definitionScopeType; }
    public void setDefinitionScopeType(String definitionScopeType) {
        this.definitionScopeType = definitionScopeType;
    }
    public UUID getDefinitionScopeId() { return definitionScopeId; }
    public void setDefinitionScopeId(UUID definitionScopeId) { this.definitionScopeId = definitionScopeId; }
    public UUID getDefinitionScopeUserId() { return definitionScopeUserId; }
    public void setDefinitionScopeUserId(UUID definitionScopeUserId) {
        this.definitionScopeUserId = definitionScopeUserId;
    }
    public boolean isPersonal() { return DEFINITION_SCOPE_USER.equals(definitionScopeType); }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getBody() { return body; }
    public void setBody(String body) { this.body = body; }
    public int getBodyTokensEst() { return bodyTokensEst; }
    public void setBodyTokensEst(int bodyTokensEst) { this.bodyTokensEst = bodyTokensEst; }
    public boolean isOversize() { return oversize; }
    public void setOversize(boolean oversize) { this.oversize = oversize; }
    public JsonNode getAttachments() { return attachments; }
    public void setAttachments(JsonNode attachments) { this.attachments = attachments; }
    public boolean isTrusted() { return trusted; }
    public void setTrusted(boolean trusted) { this.trusted = trusted; }
    public String getSourcePath() { return sourcePath; }
    public void setSourcePath(String sourcePath) { this.sourcePath = sourcePath; }
    public String getContentHash() { return contentHash; }
    public void setContentHash(String contentHash) { this.contentHash = contentHash; }
    public int getVersion() { return version; }
    public void setVersion(int version) { this.version = version; }
    public UUID getCreatedByUserId() { return createdByUserId; }
    public void setCreatedByUserId(UUID createdByUserId) { this.createdByUserId = createdByUserId; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
