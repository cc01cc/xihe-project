package com.cc01cc.p.xihe.cp.proxy;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * D-2004 §4 / DEV-017 §4: the proxy choice frozen at Run admission.
 *
 * <p>{@code registryRevision} records which registry revision the choice was resolved against, so
 * an audit can distinguish "same selection, proxy redefined" from "selection unchanged and target
 * unchanged". The row is written in the admission transaction immediately after the Run insert
 * (the FK requires it) and is never re-resolved afterwards.</p>
 */
@Entity
@Table(name = "proxy_run_freeze")
public class ProxyRunFreeze {

    @EmbeddedId
    private ProxyRunFreezeId id;

    @Column(nullable = false, length = 74)
    private String selection;

    @Column(name = "registry_revision", nullable = false)
    private long registryRevision;

    @Column(name = "frozen_at", nullable = false)
    private Instant frozenAt;

    public ProxyRunFreeze() {}

    public ProxyRunFreeze(UUID runId, ProxyExitKind exitKind, String selection, long registryRevision) {
        this.id = new ProxyRunFreezeId(runId, exitKind.wireName());
        this.selection = selection;
        this.registryRevision = registryRevision;
    }

    @PrePersist
    protected void onCreate() {
        if (frozenAt == null) {
            frozenAt = Instant.now();
        }
    }

    public ProxyRunFreezeId getId() { return id; }
    public void setId(ProxyRunFreezeId id) { this.id = id; }

    public String getSelection() { return selection; }
    public void setSelection(String selection) { this.selection = selection; }

    public long getRegistryRevision() { return registryRevision; }
    public void setRegistryRevision(long registryRevision) { this.registryRevision = registryRevision; }

    public Instant getFrozenAt() { return frozenAt; }
    public void setFrozenAt(Instant frozenAt) { this.frozenAt = frozenAt; }

    @Embeddable
    public static class ProxyRunFreezeId implements Serializable {

        @Column(name = "run_id", columnDefinition = "uuid")
        private UUID runId;

        @Column(name = "exit_kind", length = 32)
        private String exitKind;

        public ProxyRunFreezeId() {}

        public ProxyRunFreezeId(UUID runId, String exitKind) {
            this.runId = runId;
            this.exitKind = exitKind;
        }

        public UUID getRunId() { return runId; }
        public void setRunId(UUID runId) { this.runId = runId; }

        public String getExitKind() { return exitKind; }
        public void setExitKind(String exitKind) { this.exitKind = exitKind; }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof ProxyRunFreezeId that)) {
                return false;
            }
            return Objects.equals(runId, that.runId)
                    && Objects.equals(exitKind, that.exitKind);
        }

        @Override
        public int hashCode() {
            return Objects.hash(runId, exitKind);
        }
    }
}
