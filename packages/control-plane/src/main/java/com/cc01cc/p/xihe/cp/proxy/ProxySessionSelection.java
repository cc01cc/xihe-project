package com.cc01cc.p.xihe.cp.proxy;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * D-2004 §2: the session's final proxy value. No boundary columns exist here on purpose; a session
 * can only store a value inside the instance/workspace boundary.
 */
@Entity
@Table(name = "proxy_session_selection")
public class ProxySessionSelection {

    @EmbeddedId
    private ProxySessionSelectionId id;

    @Column(nullable = false, length = 74)
    private String selection;

    @Column(nullable = false)
    private long revision = 1L;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public ProxySessionSelection() {}

    public ProxySessionSelection(UUID sessionId, ProxyExitKind exitKind, String selection) {
        this.id = new ProxySessionSelectionId(sessionId, exitKind.wireName());
        this.selection = selection;
    }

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

    public ProxySessionSelectionId getId() { return id; }
    public void setId(ProxySessionSelectionId id) { this.id = id; }

    public String getSelection() { return selection; }
    public void setSelection(String selection) { this.selection = selection; }

    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getUpdatedAt() { return updatedAt; }

    @Embeddable
    public static class ProxySessionSelectionId implements Serializable {

        @Column(name = "session_id", columnDefinition = "uuid")
        private UUID sessionId;

        @Column(name = "exit_kind", length = 32)
        private String exitKind;

        public ProxySessionSelectionId() {}

        public ProxySessionSelectionId(UUID sessionId, String exitKind) {
            this.sessionId = sessionId;
            this.exitKind = exitKind;
        }

        public UUID getSessionId() { return sessionId; }
        public void setSessionId(UUID sessionId) { this.sessionId = sessionId; }

        public String getExitKind() { return exitKind; }
        public void setExitKind(String exitKind) { this.exitKind = exitKind; }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof ProxySessionSelectionId that)) {
                return false;
            }
            return Objects.equals(sessionId, that.sessionId)
                    && Objects.equals(exitKind, that.exitKind);
        }

        @Override
        public int hashCode() {
            return Objects.hash(sessionId, exitKind);
        }
    }
}
