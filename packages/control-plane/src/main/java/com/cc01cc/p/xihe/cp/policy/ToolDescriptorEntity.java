package com.cc01cc.p.xihe.cp.policy;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * task-1857: one tool's configuration descriptor.
 *
 * <p>Rows are materialized from a real source (Runtime handler / CP-owned tool / MCP alias).
 * {@code parameterSchema} is the JSON Schema of the configurable parameter object, not of the
 * tool's call arguments: call invariants (required path/command) stay in the tool surface, while
 * defaults and bounds here describe what a deployment may tune.</p>
 */
@Entity
@Table(name = "tool_descriptors")
public class ToolDescriptorEntity {

    public static final String SOURCE_RUNTIME = "RUNTIME";
    public static final String SOURCE_MCP = "MCP";

    @Id
    @Column(name = "id", nullable = false, length = 128)
    private String id;

    @Column(name = "display_name", nullable = false, length = 200)
    private String displayName;

    @Column(name = "description", nullable = false, length = 2000)
    private String description;

    @Column(name = "source", nullable = false, length = 16)
    private String source;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "parameter_schema", nullable = false, columnDefinition = "jsonb")
    private String parameterSchema;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "instance_defaults", nullable = false, columnDefinition = "jsonb")
    private String instanceDefaults;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "hard_bounds", nullable = false, columnDefinition = "jsonb")
    private String hardBounds;

    @Column(name = "configurable_levels", nullable = false, length = 64)
    private String configurableLevels;

    @Column(name = "capability_atom", nullable = false, length = 64)
    private String capabilityAtom;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @Column(name = "revision", nullable = false)
    private long revision;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getDisplayName() { return displayName; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public String getParameterSchema() { return parameterSchema; }
    public void setParameterSchema(String parameterSchema) { this.parameterSchema = parameterSchema; }
    public String getInstanceDefaults() { return instanceDefaults; }
    public void setInstanceDefaults(String instanceDefaults) { this.instanceDefaults = instanceDefaults; }
    public String getHardBounds() { return hardBounds; }
    public void setHardBounds(String hardBounds) { this.hardBounds = hardBounds; }
    public String getConfigurableLevels() { return configurableLevels; }
    public void setConfigurableLevels(String configurableLevels) { this.configurableLevels = configurableLevels; }
    public String getCapabilityAtom() { return capabilityAtom; }
    public void setCapabilityAtom(String capabilityAtom) { this.capabilityAtom = capabilityAtom; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }
    public Instant getUpdatedAt() { return updatedAt; }

    @PrePersist
    @PreUpdate
    void touch() {
        updatedAt = Instant.now();
    }
}
