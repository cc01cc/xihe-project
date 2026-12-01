package com.cc01cc.p.xihe.cp.webhook;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** JDBC lookup for the endpoint row and its owning subscription. */
@Repository
public class WebhookEndpointRepository {

    private static final RowMapper<WebhookRecords.Endpoint> MAPPER =
            WebhookEndpointRepository::map;

    private final JdbcTemplate jdbc;

    public WebhookEndpointRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<WebhookRecords.Endpoint> findEnabled(UUID endpointId) {
        List<WebhookRecords.Endpoint> rows = jdbc.query("""
                SELECT w.id, w.subscription_id, s.workspace_id, s.owner_principal_kind,
                       s.owner_principal_id, w.secret_ciphertext, w.key_version, w.enabled,
                       w.created_by, w.created_at
                FROM webhook_endpoints w
                JOIN trigger_subscriptions s ON s.id = w.subscription_id
                WHERE w.id = ?
                  AND w.enabled = TRUE
                  AND s.enabled = TRUE
                  AND s.event_type = 'webhook.received'
                  AND s.handler_kind = 'automation'
                """, MAPPER, endpointId);
        return rows.stream().findFirst();
    }

    /** Used by delivery fan-out to prove this subscription really has one endpoint. */
    public Optional<UUID> endpointForSubscription(UUID subscriptionId) {
        List<UUID> rows = jdbc.query("""
                SELECT id FROM webhook_endpoints
                WHERE subscription_id = ? AND enabled = TRUE
                """, (rs, rowNum) -> rs.getObject("id", UUID.class), subscriptionId);
        return rows.stream().findFirst();
    }

    /** Resolves the subscription that owns this endpoint id (the event subject channel). */
    public Optional<UUID> subscriptionForEndpoint(UUID endpointId) {
        List<UUID> rows = jdbc.query("""
                SELECT subscription_id FROM webhook_endpoints WHERE id = ?
                """, (rs, rowNum) -> rs.getObject("subscription_id", UUID.class), endpointId);
        return rows.stream().findFirst();
    }

    /** Used by fan-out to prove a webhook event belongs to the endpoint's owning subscription. */
    public Optional<UUID> endpointIdForSubscription(UUID subscriptionId) {
        List<UUID> rows = jdbc.query("""
                SELECT id FROM webhook_endpoints
                WHERE subscription_id = ? AND enabled = TRUE
                """, (rs, rowNum) -> rs.getObject("id", UUID.class), subscriptionId);
        return rows.stream().findFirst();
    }

    public void insert(UUID endpointId, UUID subscriptionId, String ciphertext, String keyVersion,
                       UUID createdBy) {
        jdbc.update("""
                INSERT INTO webhook_endpoints (
                    id, subscription_id, secret_ciphertext, key_version, enabled, created_by
                ) VALUES (?, ?, ?, ?, TRUE, ?)
                """, endpointId, subscriptionId, ciphertext, keyVersion, createdBy);
    }

    public int setEnabled(UUID endpointId, boolean enabled) {
        return jdbc.update("""
                UPDATE webhook_endpoints
                SET enabled = ?, updated_at = ?
                WHERE id = ?
                """, enabled, Timestamp.from(Instant.now()), endpointId);
    }

    private static WebhookRecords.Endpoint map(ResultSet rs, int rowNum) throws SQLException {
        Timestamp createdAt = rs.getTimestamp("created_at");
        return new WebhookRecords.Endpoint(
                rs.getObject("id", UUID.class),
                rs.getObject("subscription_id", UUID.class),
                rs.getObject("workspace_id", UUID.class),
                rs.getString("owner_principal_kind"),
                rs.getObject("owner_principal_id", UUID.class),
                rs.getString("secret_ciphertext"),
                rs.getString("key_version"),
                rs.getBoolean("enabled"),
                rs.getObject("created_by", UUID.class),
                createdAt == null ? null : createdAt.toInstant());
    }
}
