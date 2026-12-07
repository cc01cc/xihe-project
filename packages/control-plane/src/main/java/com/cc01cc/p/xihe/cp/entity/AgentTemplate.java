package com.cc01cc.p.xihe.cp.entity;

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
 * task-1914: one Agent template, stored as its own row instead of an entry inside the
 * {@code agent-config} document.
 *
 * <p>A template carries configuration only. It never carries state: no memory, calendar, token,
 * run, session or credential. The created principal freezes a copy in
 * {@code agent_principals.template_snapshot}, so a later template edit or version bump does not
 * rewrite an Agent that already exists.</p>
 *
 * <p>{@code scope}/{@code scope_id} mirror the four config layers: {@code instance} and
 * {@code workspace-default} are deployment-wide (null scope id), {@code user} carries the user id,
 * {@code workspace} carries the workspace id. A system template (decision/context/tool/skill guard)
 * is {@code category=system} plus a {@code template_kind}; an ordinary template has both null.</p>
 */
@Entity
@Table(name = "agent_templates")
public class AgentTemplate {

    public static final String SCOPE_INSTANCE = "instance";
    public static final String SCOPE_WORKSPACE_DEFAULT = "workspace-default";
    public static final String SCOPE_USER = "user";
    public static final String SCOPE_WORKSPACE = "workspace";

    public static final String CATEGORY_SYSTEM = "system";
    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_ARCHIVED = "archived";

    public static final String TOOL_MODE_NONE = "none";
    public static final String TOOL_MODE_WORKSPACE = "workspace";

    @Id
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "scope", nullable = false, length = 32)
    private String scope;

    @Column(name = "scope_id", columnDefinition = "uuid")
    private UUID scopeId;

    @Column(name = "category", length = 32)
    private String category;

    @Column(name = "template_kind", length = 64)
    private String templateKind;

    @Column(name = "name", nullable = false, columnDefinition = "TEXT")
    private String name;

    @Column(name = "description", nullable = false, columnDefinition = "TEXT")
    private String description = "";

    @Column(name = "persona", columnDefinition = "TEXT")
    private String persona;

    @Column(name = "system_prompt", nullable = false, columnDefinition = "TEXT")
    private String systemPrompt;

    /** {@code {"provider": "...", "model": "..."}} or null; provider/model intent only. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "model_intent", columnDefinition = "jsonb")
    private JsonNode modelIntent;

    @Column(name = "tool_mode", nullable = false, length = 16)
    private String toolMode = TOOL_MODE_NONE;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "allowed_tools", columnDefinition = "jsonb")
    private JsonNode allowedTools;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "allowed_skills", columnDefinition = "jsonb")
    private JsonNode allowedSkills;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "hooks", columnDefinition = "jsonb")
    private JsonNode hooks;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "context_policy", columnDefinition = "jsonb")
    private JsonNode contextPolicy;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "delegation_policy", columnDefinition = "jsonb")
    private JsonNode delegationPolicy;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "default_grants", nullable = false, columnDefinition = "jsonb")
    private JsonNode defaultGrants;

    /** The preset this template draws its permission atoms from, in the same scope. */
    @Column(name = "preset_id", nullable = false, columnDefinition = "uuid")
    private UUID presetId;

    /** task-1924: the declared opt-in state; the lifecycle enable is still a separate principal act. */
    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    /** task-1924: the readable projection of a guard template's hooks. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "trigger_subscriptions", columnDefinition = "jsonb")
    private JsonNode triggerSubscriptions;

    @Column(name = "version", nullable = false)
    private int version = 1;

    @Column(name = "status", nullable = false, length = 16)
    private String status = STATUS_ACTIVE;

    @Column(name = "created_from", nullable = false, length = 32)
    private String createdFrom = "config-migration";

    /** Set when the template was produced by `save-as-template` from an Agent. */
    @Column(name = "source_principal_id", columnDefinition = "uuid")
    private UUID sourcePrincipalId;

    @Column(name = "created_by", columnDefinition = "uuid")
    private UUID createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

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
        if (description == null) {
            description = "";
        }
        if (status == null) {
            status = STATUS_ACTIVE;
        }
        if (createdFrom == null) {
            createdFrom = "config-migration";
        }
        if (version < 1) {
            version = 1;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public boolean isSystem() {
        return CATEGORY_SYSTEM.equals(category);
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public String getScope() { return scope; }
    public void setScope(String scope) { this.scope = scope; }

    public UUID getScopeId() { return scopeId; }
    public void setScopeId(UUID scopeId) { this.scopeId = scopeId; }

    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }

    public String getTemplateKind() { return templateKind; }
    public void setTemplateKind(String templateKind) { this.templateKind = templateKind; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getPersona() { return persona; }
    public void setPersona(String persona) { this.persona = persona; }

    public String getSystemPrompt() { return systemPrompt; }
    public void setSystemPrompt(String systemPrompt) { this.systemPrompt = systemPrompt; }

    public JsonNode getModelIntent() { return modelIntent; }
    public void setModelIntent(JsonNode modelIntent) { this.modelIntent = modelIntent; }

    public String getToolMode() { return toolMode; }
    public void setToolMode(String toolMode) { this.toolMode = toolMode; }

    public JsonNode getAllowedTools() { return allowedTools; }
    public void setAllowedTools(JsonNode allowedTools) { this.allowedTools = allowedTools; }

    public JsonNode getAllowedSkills() { return allowedSkills; }
    public void setAllowedSkills(JsonNode allowedSkills) { this.allowedSkills = allowedSkills; }

    public JsonNode getHooks() { return hooks; }
    public void setHooks(JsonNode hooks) { this.hooks = hooks; }

    public JsonNode getContextPolicy() { return contextPolicy; }
    public void setContextPolicy(JsonNode contextPolicy) { this.contextPolicy = contextPolicy; }

    public JsonNode getDelegationPolicy() { return delegationPolicy; }
    public void setDelegationPolicy(JsonNode delegationPolicy) { this.delegationPolicy = delegationPolicy; }

    public JsonNode getDefaultGrants() { return defaultGrants; }
    public void setDefaultGrants(JsonNode defaultGrants) { this.defaultGrants = defaultGrants; }

    public UUID getPresetId() { return presetId; }
    public void setPresetId(UUID presetId) { this.presetId = presetId; }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public JsonNode getTriggerSubscriptions() { return triggerSubscriptions; }
    public void setTriggerSubscriptions(JsonNode triggerSubscriptions) {
        this.triggerSubscriptions = triggerSubscriptions;
    }

    public int getVersion() { return version; }
    public void setVersion(int version) { this.version = version; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getCreatedFrom() { return createdFrom; }
    public void setCreatedFrom(String createdFrom) { this.createdFrom = createdFrom; }

    public UUID getSourcePrincipalId() { return sourcePrincipalId; }
    public void setSourcePrincipalId(UUID sourcePrincipalId) { this.sourcePrincipalId = sourcePrincipalId; }

    public UUID getCreatedBy() { return createdBy; }
    public void setCreatedBy(UUID createdBy) { this.createdBy = createdBy; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
