package com.cc01cc.p.xihe.cp.principal.entity;

import com.cc01cc.p.xihe.cp.persistence.entity.UuidStringConverter;

import tools.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "agent_principals")
public class AgentPrincipal {

    public static final String DATA_PARTITION_PRINCIPAL = "principal";
    public static final String DATA_PARTITION_ACTING_USER = "acting_user";
    public static final String DATA_PARTITION_WORKSPACE = "workspace";
    public static final String CONTENT_VISIBILITY_OWNER_METADATA_ONLY = "owner_metadata_only";
    public static final String CONTENT_VISIBILITY_OWNER_CONTENT_WITH_CONSENT = "owner_content_with_consent";
    public static final String CONTENT_VISIBILITY_OWNER_CONTENT_ALWAYS = "owner_content_always";
    public static final String CONTENT_VISIBILITY_BREAK_GLASS_ONLY = "break_glass_only";

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", columnDefinition = "uuid")
    private UUID id;

    @Column(name = "name", nullable = false, columnDefinition = "TEXT")
    private String name;

    @Column(name = "template_id", columnDefinition = "TEXT")
    private String templateId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "template_snapshot", columnDefinition = "jsonb")
    private JsonNode templateSnapshot;

    @Column(name = "created_by_user_id", nullable = false, length = 36)
    @Convert(converter = UuidStringConverter.class)
    private String createdByUserId;

    /** D-2002: the one accountable human. Provenance ({@link #createdByUserId}) is not ownership. */
    @Column(name = "agent_owner_user_id", nullable = false, columnDefinition = "uuid")
    private UUID agentOwnerUserId;

    @Column(name = "data_partition", nullable = false)
    private String dataPartition = DATA_PARTITION_PRINCIPAL;

    @Column(name = "content_visibility_policy", nullable = false)
    private String contentVisibilityPolicy = CONTENT_VISIBILITY_OWNER_METADATA_ONLY;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "disabled_at")
    private Instant disabledAt;

    /** Provenance only: USER = an ordinary organization member; SYSTEM_PRESET = a system asset. */
    public static final String ORIGIN_USER = "USER";
    public static final String ORIGIN_SYSTEM_PRESET = "SYSTEM_PRESET";

    @jakarta.persistence.Column(name = "origin", nullable = false, length = 16)
    private String origin = ORIGIN_USER;

    /** PLAN-0625 (V95): the agent-config preset id; null for user principals. */
    @jakarta.persistence.Column(name = "preset_id")
    private String presetId;

    /** PLAN-0625 (V96): hook subscriptions — runtime single-read surface for the approval gate. */
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @jakarta.persistence.Column(name = "hooks", columnDefinition = "jsonb")
    private tools.jackson.databind.JsonNode hooks;

    /**
     * PLAN-0629 M1 (D29-21 / D23-20): the subject's memory policy document
     * {@code {"memory":{"enabled":false,"writeMode":"off","types":["profile","fact"]}}}.
     *
     * <p>D23-20 keeps this on the subject instead of the {@code model-config} config domain, and V92
     * created the nullable {@code jsonb} column — this field is its first writer and first reader.
     * {@code null} = no policy (memory off). Shape validation has a single write-side gate:
     * {@code policy.ContextPolicyValidator}.</p>
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "context_policy", columnDefinition = "jsonb")
    private JsonNode contextPolicy;

    /**
     * PLAN-0630 M1: the subject's delegation budget {@code {"maxCount":8,"maxDepth":3}} (V100).
     *
     * <p>Same shape decision as {@link #contextPolicy} (D23-20): the budget is a property of the
     * subject, so it is a column here rather than a key in a config domain. {@code null} = code
     * defaults, and only the <b>root</b> subject's document is read (a sub-agent's own limits are inert
     * while it acts as a subagent). Shape validation has a single gate:
     * {@code policy.DelegationPolicyValidator}.</p>
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "delegation_policy", columnDefinition = "jsonb")
    private JsonNode delegationPolicy;

    /** Model intent only — the principal never holds a provider connection (resolved at run time). */
    @Column(name = "default_model_provider", columnDefinition = "TEXT")
    private String defaultModelProvider;

    @Column(name = "default_model_name", columnDefinition = "TEXT")
    private String defaultModelName;

    /** {@code [{provider,model}]} or null = unrestricted. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "allowed_models", columnDefinition = "jsonb")
    private JsonNode allowedModels;

    /**
     * task-1914: clone provenance. {@code clonedFromPrincipalId} is the immediate source of this
     * clone and {@code cloneRootPrincipalId} the principal that started the clone chain. Neither is
     * an ownership relation: D-2002 ownership stays {@link #agentOwnerUserId}.
     */
    @Column(name = "cloned_from_principal_id", columnDefinition = "uuid")
    private UUID clonedFromPrincipalId;

    @Column(name = "clone_root_principal_id", columnDefinition = "uuid")
    private UUID cloneRootPrincipalId;

    /**
     * task-1889: target-side consent — may another principal name this Agent as a spawn target?
     * The default is {@code true} so the historical delegation graph keeps working; only an
     * explicit target-side refusal excludes this Agent from new spawns.
     */
    @Column(name = "accepts_delegation", nullable = false)
    private boolean acceptsDelegation = true;

    public AgentPrincipal() {}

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

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getTemplateId() { return templateId; }
    public void setTemplateId(String templateId) { this.templateId = templateId; }

    public JsonNode getTemplateSnapshot() { return templateSnapshot; }
    public void setTemplateSnapshot(JsonNode templateSnapshot) { this.templateSnapshot = templateSnapshot; }

    public String getCreatedByUserId() { return createdByUserId; }
    public void setCreatedByUserId(String createdByUserId) { this.createdByUserId = createdByUserId; }

    public UUID getAgentOwnerUserId() { return agentOwnerUserId; }
    public void setAgentOwnerUserId(UUID agentOwnerUserId) { this.agentOwnerUserId = agentOwnerUserId; }

    public String getDataPartition() { return dataPartition; }
    public void setDataPartition(String dataPartition) { this.dataPartition = dataPartition; }

    public String getContentVisibilityPolicy() { return contentVisibilityPolicy; }
    public void setContentVisibilityPolicy(String contentVisibilityPolicy) {
        this.contentVisibilityPolicy = contentVisibilityPolicy;
    }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getDisabledAt() { return disabledAt; }
    public void setDisabledAt(Instant disabledAt) { this.disabledAt = disabledAt; }

    public String getOrigin() { return origin; }
    public void setOrigin(String origin) { this.origin = origin; }
    public String getPresetId() { return presetId; }
    public void setPresetId(String presetId) { this.presetId = presetId; }
    public tools.jackson.databind.JsonNode getHooks() { return hooks; }
    public void setHooks(tools.jackson.databind.JsonNode hooks) { this.hooks = hooks; }
    public JsonNode getContextPolicy() { return contextPolicy; }
    public void setContextPolicy(JsonNode contextPolicy) { this.contextPolicy = contextPolicy; }
    public JsonNode getDelegationPolicy() { return delegationPolicy; }
    public void setDelegationPolicy(JsonNode delegationPolicy) { this.delegationPolicy = delegationPolicy; }

    /** True only for the builtin system preset, identified by provenance. */
    public boolean isSystemPreset() { return ORIGIN_SYSTEM_PRESET.equals(origin); }

    public String getDefaultModelProvider() { return defaultModelProvider; }
    public void setDefaultModelProvider(String defaultModelProvider) {
        this.defaultModelProvider = defaultModelProvider;
    }

    public String getDefaultModelName() { return defaultModelName; }
    public void setDefaultModelName(String defaultModelName) { this.defaultModelName = defaultModelName; }

    public JsonNode getAllowedModels() { return allowedModels; }
    public void setAllowedModels(JsonNode allowedModels) { this.allowedModels = allowedModels; }

    public UUID getClonedFromPrincipalId() { return clonedFromPrincipalId; }
    public void setClonedFromPrincipalId(UUID clonedFromPrincipalId) {
        this.clonedFromPrincipalId = clonedFromPrincipalId;
    }

    public UUID getCloneRootPrincipalId() { return cloneRootPrincipalId; }
    public void setCloneRootPrincipalId(UUID cloneRootPrincipalId) {
        this.cloneRootPrincipalId = cloneRootPrincipalId;
    }

    public boolean isAcceptsDelegation() { return acceptsDelegation; }
    public void setAcceptsDelegation(boolean acceptsDelegation) { this.acceptsDelegation = acceptsDelegation; }
}
