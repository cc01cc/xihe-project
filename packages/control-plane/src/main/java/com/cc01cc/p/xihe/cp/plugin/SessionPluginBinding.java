package com.cc01cc.p.xihe.cp.plugin;

import tools.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "session_plugin_bindings")
@IdClass(SessionPluginBinding.AttachmentKey.class)
public class SessionPluginBinding {
    @Id
    @Column(name = "session_id", columnDefinition = "uuid", nullable = false)
    private UUID sessionId;
    @Id
    @Column(name = "binding_id", columnDefinition = "uuid", nullable = false)
    private UUID bindingId;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "snapshot", nullable = false, columnDefinition = "jsonb")
    private JsonNode snapshot;
    @Column(name = "revision", nullable = false)
    private int revision;
    @Column(name = "attached_at", nullable = false)
    private Instant attachedAt;
    @Column(name = "detached_at")
    private Instant detachedAt;
    protected SessionPluginBinding() {
    }
    public SessionPluginBinding(UUID sessionId, UUID bindingId, JsonNode snapshot) {
        this(sessionId, bindingId, snapshot, 1);
    }
    public SessionPluginBinding(UUID sessionId, UUID bindingId, JsonNode snapshot, int revision) {
        this.sessionId = sessionId;
        this.bindingId = bindingId;
        this.snapshot = snapshot;
        this.revision = revision;
        this.attachedAt = Instant.now();
    }
    public UUID getSessionId() {
        return sessionId;
    }
    public UUID getBindingId() {
        return bindingId;
    }
    public JsonNode getSnapshot() {
        return snapshot;
    }
    public int getRevision() {
        return revision;
    }
    public Instant getAttachedAt() {
        return attachedAt;
    }
    public Instant getDetachedAt() {
        return detachedAt;
    }
    public boolean isActive() {
        return detachedAt == null;
    }
    public void reattach(JsonNode freshSnapshot, int revision) {
        this.snapshot = freshSnapshot;
        this.revision = revision;
        this.attachedAt = Instant.now();
        this.detachedAt = null;
    }
    public void detach(int revision) {
        this.revision = revision;
        this.detachedAt = Instant.now();
    }
    public static class AttachmentKey implements Serializable {
        private static final long serialVersionUID = 1L;
        private UUID sessionId;
        private UUID bindingId;
        public AttachmentKey() {
        }
        public AttachmentKey(UUID sessionId, UUID bindingId) {
            this.sessionId = sessionId;
            this.bindingId = bindingId;
        }
        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof AttachmentKey key)) {
                return false;
            }
            return Objects.equals(sessionId, key.sessionId)
                    && Objects.equals(bindingId, key.bindingId);
        }
        @Override
        public int hashCode() {
            return Objects.hash(sessionId, bindingId);
        }
    }
}
