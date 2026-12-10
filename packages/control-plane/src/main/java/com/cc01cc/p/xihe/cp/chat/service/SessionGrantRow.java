package com.cc01cc.p.xihe.cp.chat.service;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

/**
 * task-2207: one Session's grant document (the fourth layer of the five-layer model).
 *
 * <p>Only narrowing is stored. Each column keeps the {@code NULL | [] | [..]} distinction:
 * {@code NULL} means "inherit the layer above", {@code []} means "explicitly nothing". The values
 * are validated against the workspace pool and the Agent template baseline on every write and at
 * admission; this row never carries a hard bound.</p>
 */
@Entity
@Table(name = "session_grants")
public class SessionGrantRow {

    @Id
    @Column(name = "session_id", columnDefinition = "uuid")
    private UUID sessionId;

    @Column(name = "revision", nullable = false)
    private long revision = 1;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "mcp_servers", columnDefinition = "jsonb")
    private JsonNode mcpServers;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "tool_names", columnDefinition = "jsonb")
    private JsonNode toolNames;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "skill_ids", columnDefinition = "jsonb")
    private JsonNode skillIds;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "credential_ids", columnDefinition = "jsonb")
    private JsonNode credentialIds;

    @Column(name = "updated_by", columnDefinition = "uuid")
    private UUID updatedBy;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @PrePersist
    @PreUpdate
    protected void touch() {
        updatedAt = Instant.now();
    }

    public UUID getSessionId() { return sessionId; }
    public void setSessionId(UUID sessionId) { this.sessionId = sessionId; }

    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }

    public JsonNode getMcpServers() { return mcpServers; }
    public void setMcpServers(JsonNode mcpServers) { this.mcpServers = mcpServers; }

    public JsonNode getToolNames() { return toolNames; }
    public void setToolNames(JsonNode toolNames) { this.toolNames = toolNames; }

    public JsonNode getSkillIds() { return skillIds; }
    public void setSkillIds(JsonNode skillIds) { this.skillIds = skillIds; }

    public JsonNode getCredentialIds() { return credentialIds; }
    public void setCredentialIds(JsonNode credentialIds) { this.credentialIds = credentialIds; }

    public UUID getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(UUID updatedBy) { this.updatedBy = updatedBy; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
