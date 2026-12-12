package com.cc01cc.p.xihe.cp.plugin;

import tools.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "plugin_bindings")
public class PluginBinding {
    public static final String SCOPE_WORKSPACE = "workspace";
    public static final String GRANT_SOURCE_BINDING = "plugin_binding";
    public static final String GRANT_SOURCE_DEFAULT = "default";
    @Id
    @Column(name = "id", columnDefinition = "uuid", nullable = false)
    private UUID id;
    @Column(name = "plugin_id", nullable = false, length = 128)
    private String pluginId;
    @Column(name = "digest", nullable = false, length = 80)
    private String digest;
    @Column(name = "version", nullable = false, length = 64)
    private String version;
    @Column(name = "workspace_id", columnDefinition = "uuid", nullable = false)
    private UUID workspaceId;
    @Column(name = "scope_type", nullable = false, length = 16)
    private String scopeType;
    @Column(name = "state", nullable = false, length = 16)
    private String state;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "granted_atoms", nullable = false, columnDefinition = "jsonb")
    private JsonNode grantedAtoms;
    @Column(name = "grant_source", nullable = false, length = 32)
    private String grantSource;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    protected PluginBinding() {
    }
    public PluginBinding(UUID workspaceId, Plugin plugin, PluginBindingState state,
            JsonNode grantedAtoms, String grantSource) {
        this.id = UUID.randomUUID();
        this.workspaceId = workspaceId;
        this.pluginId = plugin.getId();
        this.digest = plugin.getDigest();
        this.version = plugin.getVersion();
        this.scopeType = SCOPE_WORKSPACE;
        this.state = state.wire();
        this.grantedAtoms = grantedAtoms;
        this.grantSource = grantSource;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }
    public UUID getId() {
        return id;
    }
    public String getPluginId() {
        return pluginId;
    }
    public String getDigest() {
        return digest;
    }
    public String getVersion() {
        return version;
    }
    public UUID getWorkspaceId() {
        return workspaceId;
    }
    public String getScopeType() {
        return scopeType;
    }
    public PluginBindingState state() {
        return PluginBindingState.of(state);
    }
    public JsonNode getGrantedAtoms() {
        return grantedAtoms;
    }
    public List<String> grantedAtomList() {
        List<String> atoms = new ArrayList<>();
        if (grantedAtoms != null && grantedAtoms.isArray()) {
            grantedAtoms.forEach(atom -> atoms.add(atom.asText()));
        }
        return List.copyOf(atoms);
    }
    public String grantSource() {
        return grantSource;
    }
    public void setState(PluginBindingState next) {
        this.state = next.wire();
        this.updatedAt = Instant.now();
    }
    public void replaceGrantedAtoms(JsonNode atoms, String source) {
        this.grantedAtoms = atoms;
        this.grantSource = source;
        this.updatedAt = Instant.now();
    }
    public Instant getCreatedAt() {
        return createdAt;
    }
    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
