package com.cc01cc.p.xihe.cp.policy;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** task-1857: one tool's value at one layer (instance / workspace / session). */
@Entity
@Table(name = "tool_settings")
public class ToolSettingEntity {

    @Embeddable
    public static class Key implements Serializable {
        @Column(name = "tool_id", nullable = false, length = 128)
        private String toolId;

        @Column(name = "layer", nullable = false, length = 16)
        private String layer;

        @Column(name = "scope_id", nullable = false, length = 36)
        private String scopeId;

        public Key() {
        }

        public Key(String toolId, String layer, String scopeId) {
            this.toolId = toolId;
            this.layer = layer;
            this.scopeId = scopeId;
        }

        public String getToolId() { return toolId; }
        public String getLayer() { return layer; }
        public String getScopeId() { return scopeId; }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof Key key)) {
                return false;
            }
            return Objects.equals(toolId, key.toolId)
                    && Objects.equals(layer, key.layer)
                    && Objects.equals(scopeId, key.scopeId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(toolId, layer, scopeId);
        }
    }

    @EmbeddedId
    private Key id;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "values_json", nullable = false, columnDefinition = "jsonb")
    private String valuesJson;

    /** Workspace-only narrower bounds; instance/session rows keep this as an empty object. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "bounds_json", nullable = false, columnDefinition = "jsonb")
    private String boundsJson;

    @Column(name = "revision", nullable = false)
    private long revision;

    @Column(name = "updated_by", nullable = false, length = 128)
    private String updatedBy;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** Empty scope is stored as {@code -}; a JDK null cannot participate in a primary key. */
    public static String scopeKey(UUID scopeId) {
        return scopeId == null ? "-" : scopeId.toString();
    }

    public static String scopeKey(String scopeId) {
        return scopeId == null || scopeId.isBlank() ? "-" : scopeId;
    }

    public Key getId() { return id; }
    public void setId(Key id) { this.id = id; }
    public String getValuesJson() { return valuesJson; }
    public void setValuesJson(String valuesJson) { this.valuesJson = valuesJson; }
    public String getBoundsJson() { return boundsJson; }
    public void setBoundsJson(String boundsJson) { this.boundsJson = boundsJson; }
    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }
    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }
    public Instant getUpdatedAt() { return updatedAt; }

    @PrePersist
    @PreUpdate
    void touch() {
        updatedAt = Instant.now();
    }
}
