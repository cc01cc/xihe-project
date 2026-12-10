package com.cc01cc.p.xihe.cp.chat.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * task-1859: the Session's desired value for one config key.
 *
 * <p>{@code sessions.config_snapshot} keeps the clamped effective value. This table keeps what the
 * user asked for, so an instance bound tightening and later loosening can restore the original
 * intent without rewriting the user/workspace rows.</p>
 */
@Entity
@Table(name = "session_config_overrides")
@IdClass(SessionConfigOverrideEntity.Key.class)
public class SessionConfigOverrideEntity {

    @Id
    @Column(name = "session_id", columnDefinition = "uuid")
    private UUID sessionId;

    @Id
    @Column(name = "config_key", length = 200)
    private String configKey;

    @Column(columnDefinition = "TEXT")
    private String value;

    @Column(nullable = false)
    private long revision = 1L;

    @Column(name = "updated_by", length = 64)
    private String updatedBy;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public SessionConfigOverrideEntity() {}

    @PrePersist
    protected void onCreate() {
        updatedAt = Instant.now();
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public UUID getSessionId() { return sessionId; }
    public void setSessionId(UUID sessionId) { this.sessionId = sessionId; }

    public String getConfigKey() { return configKey; }
    public void setConfigKey(String configKey) { this.configKey = configKey; }

    public String getValue() { return value; }
    public void setValue(String value) { this.value = value; }

    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }

    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }

    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }

    /** Composite key type required by {@link IdClass}. */
    public static class Key implements Serializable {
        private UUID sessionId;
        private String configKey;

        public Key() {}

        public Key(UUID sessionId, String configKey) {
            this.sessionId = sessionId;
            this.configKey = configKey;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Key key)) {
                return false;
            }
            return Objects.equals(sessionId, key.sessionId)
                    && Objects.equals(configKey, key.configKey);
        }

        @Override
        public int hashCode() {
            return Objects.hash(sessionId, configKey);
        }
    }
}
