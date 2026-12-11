package com.cc01cc.p.xihe.cp.proxy;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * D-2004 §2: one approved proxy in the instance registry.
 *
 * <p>The row stores a credential <b>reference</b>, never a value. There is deliberately no
 * username/password column and no resolved-IP column: proxy authentication goes through the
 * credential manager, and a resolved address would go stale after the first DNS change.</p>
 */
@Entity
@Table(name = "proxy_registry")
public class ProxyRegistryEntry {

    public static final String HEALTH_UNKNOWN = "unknown";
    public static final String HEALTH_HEALTHY = "healthy";
    public static final String HEALTH_UNREACHABLE = "unreachable";
    public static final String HEALTH_AUTH_FAILED = "auth_failed";
    public static final String HEALTH_DISABLED = "disabled";

    @Id
    @Column(columnDefinition = "uuid")
    private UUID id;

    @Column(name = "proxy_key", nullable = false, length = 64, unique = true)
    private String proxyKey;

    @Column(nullable = false, length = 255)
    private String label;

    @Column(nullable = false, length = 16)
    private String protocol;

    @Column(nullable = false, length = 255)
    private String host;

    @Column(nullable = false)
    private int port;

    @Column(name = "credential_id", columnDefinition = "uuid")
    private UUID credentialId;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "no_proxy", columnDefinition = "text array")
    private String[] noProxy;

    @Column(name = "exit_kind", nullable = false, length = 32)
    private String exitKind;

    @Column(name = "health_status", nullable = false, length = 24)
    private String healthStatus = HEALTH_UNKNOWN;

    @Column(name = "health_message", length = 512)
    private String healthMessage;

    @Column(name = "health_checked_at")
    private Instant healthCheckedAt;

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(nullable = false)
    private long revision = 1L;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public ProxyRegistryEntry() {}

    @PrePersist
    protected void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }

    public String getProxyKey() { return proxyKey; }
    public void setProxyKey(String proxyKey) { this.proxyKey = proxyKey; }

    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }

    public String getProtocol() { return protocol; }
    public void setProtocol(String protocol) { this.protocol = protocol; }

    public String getHost() { return host; }
    public void setHost(String host) { this.host = host; }

    public int getPort() { return port; }
    public void setPort(int port) { this.port = port; }

    public UUID getCredentialId() { return credentialId; }
    public void setCredentialId(UUID credentialId) { this.credentialId = credentialId; }

    public List<String> getNoProxy() {
        return noProxy == null ? List.of() : List.of(noProxy);
    }

    public void setNoProxy(List<String> entries) {
        noProxy = entries == null || entries.isEmpty() ? null : entries.toArray(String[]::new);
    }

    public String getExitKind() { return exitKind; }
    public void setExitKind(String exitKind) { this.exitKind = exitKind; }

    public String getHealthStatus() { return healthStatus; }
    public void setHealthStatus(String healthStatus) { this.healthStatus = healthStatus; }

    public String getHealthMessage() { return healthMessage; }
    public void setHealthMessage(String healthMessage) { this.healthMessage = healthMessage; }

    public Instant getHealthCheckedAt() { return healthCheckedAt; }
    public void setHealthCheckedAt(Instant healthCheckedAt) { this.healthCheckedAt = healthCheckedAt; }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }

    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
