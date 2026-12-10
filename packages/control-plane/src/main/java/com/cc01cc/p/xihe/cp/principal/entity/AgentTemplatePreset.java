package com.cc01cc.p.xihe.cp.principal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

/**
 * task-1914: the permission atom set a template draws from.
 *
 * <p>The create path copies {@code permissions} into the frozen principal snapshot. Keeping the
 * atoms in their own row (rather than inline in the template) preserves the existing
 * "a template references a preset in the same scope" contract without a JSON list that a single
 * write could replace.</p>
 */
@Entity
@Table(name = "agent_template_presets")
public class AgentTemplatePreset {

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "scope", nullable = false, length = 32)
    private String scope;

    @Column(name = "scope_id", columnDefinition = "uuid")
    private UUID scopeId;

    @Column(name = "preset_id", nullable = false, columnDefinition = "uuid")
    private UUID presetId;

    @Column(name = "name", nullable = false, columnDefinition = "TEXT")
    private String name;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "permissions", nullable = false, columnDefinition = "jsonb")
    private JsonNode permissions;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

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

    public String getScope() { return scope; }
    public void setScope(String scope) { this.scope = scope; }

    public UUID getScopeId() { return scopeId; }
    public void setScopeId(UUID scopeId) { this.scopeId = scopeId; }

    public UUID getPresetId() { return presetId; }
    public void setPresetId(UUID presetId) { this.presetId = presetId; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public JsonNode getPermissions() { return permissions; }
    public void setPermissions(JsonNode permissions) { this.permissions = permissions; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
