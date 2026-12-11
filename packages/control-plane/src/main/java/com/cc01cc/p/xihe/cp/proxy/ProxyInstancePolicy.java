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

/**
 * D-2004 §2: the instance default and the hard boundary, one row per exit kind.
 *
 * <p>{@code approvedProxyKeys} is the approved set a workspace may narrow inside. Keeping the
 * approved set on the same row as the default prevents a second "approved proxies" table from
 * drifting from the default it is supposed to bound.</p>
 */
@Entity
@Table(name = "proxy_instance_policy")
public class ProxyInstancePolicy {

    @Id
    @Column(name = "exit_kind", length = 32)
    private String exitKind;

    @Column(name = "default_selection", nullable = false, length = 74)
    private String defaultSelection = ProxySelection.DIRECT;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "approved_proxy_keys", nullable = false, columnDefinition = "text array")
    private String[] approvedProxyKeys = new String[0];

    @Column(name = "allow_direct", nullable = false)
    private boolean allowDirect = true;

    @Column(nullable = false)
    private long revision = 1L;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public ProxyInstancePolicy() {}

    @PrePersist
    protected void onCreate() {
        updatedAt = Instant.now();
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public String getExitKind() { return exitKind; }
    public void setExitKind(String exitKind) { this.exitKind = exitKind; }

    public String getDefaultSelection() { return defaultSelection; }
    public void setDefaultSelection(String defaultSelection) { this.defaultSelection = defaultSelection; }

    public List<String> getApprovedProxyKeys() {
        return approvedProxyKeys == null ? List.of() : List.of(approvedProxyKeys);
    }

    public void setApprovedProxyKeys(List<String> keys) {
        approvedProxyKeys = keys == null || keys.isEmpty() ? new String[0] : keys.toArray(String[]::new);
    }

    public boolean isAllowDirect() { return allowDirect; }
    public void setAllowDirect(boolean allowDirect) { this.allowDirect = allowDirect; }

    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }

    public Instant getUpdatedAt() { return updatedAt; }
}
