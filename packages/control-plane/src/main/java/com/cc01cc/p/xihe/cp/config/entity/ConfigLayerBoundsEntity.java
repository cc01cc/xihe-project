package com.cc01cc.p.xihe.cp.config.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * task-1859: one narrowing bound declared at one config layer.
 *
 * <p>Bounds are not values. The declaration table keeps the global type/constraint; every
 * applicable layer bound is intersected into the effective bound for that key. Scope binding
 * mirrors {@code config}: instance/workspace-default use {@code -}, user carries the user id,
 * workspace carries the workspace id.</p>
 */
@Entity
@Table(name = "config_layer_bounds")
public class ConfigLayerBoundsEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false, length = 24)
    private String layer;

    @Column(name = "scope_id", nullable = false, length = 64)
    private String scopeId = "-";

    @Column(name = "config_key", nullable = false, length = 200)
    private String configKey;

    @Column(name = "min_value")
    private BigDecimal minValue;

    @Column(name = "max_value")
    private BigDecimal maxValue;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "enum_values", columnDefinition = "text array")
    private String[] enumValues;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(columnDefinition = "text array")
    private String[] allowlist;

    @Column(length = 512)
    private String pattern;

    @Column(nullable = false, length = 16)
    private String mode = "reject";

    @Column(nullable = false)
    private long revision = 1L;

    @Column(name = "updated_by", length = 64)
    private String updatedBy;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public ConfigLayerBoundsEntity() {}

    @PrePersist
    protected void onCreate() {
        updatedAt = Instant.now();
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public String getLayer() { return layer; }
    public void setLayer(String layer) { this.layer = layer; }

    public String getScopeId() { return scopeId; }
    public void setScopeId(String scopeId) { this.scopeId = scopeId; }

    public String getConfigKey() { return configKey; }
    public void setConfigKey(String configKey) { this.configKey = configKey; }

    public BigDecimal getMinValue() { return minValue; }
    public void setMinValue(BigDecimal minValue) { this.minValue = minValue; }

    public BigDecimal getMaxValue() { return maxValue; }
    public void setMaxValue(BigDecimal maxValue) { this.maxValue = maxValue; }

    public String[] getEnumValues() { return enumValues; }
    public void setEnumValues(String[] enumValues) { this.enumValues = enumValues; }

    public String[] getAllowlist() { return allowlist; }
    public void setAllowlist(String[] allowlist) { this.allowlist = allowlist; }

    public String getPattern() { return pattern; }
    public void setPattern(String pattern) { this.pattern = pattern; }

    public String getMode() { return mode; }
    public void setMode(String mode) { this.mode = mode; }

    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }

    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
