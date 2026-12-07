package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerEventStore;
import com.cc01cc.p.xihe.cp.event.TriggerJson;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.TriggerTypes;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Subscription and delivery persistence; every ownership transfer is a conditional UPDATE. */
@Repository
public class TriggerDeliveryStore {

    public static final int MAX_ATTEMPTS = 8;

    private static final RowMapper<TriggerRecords.Subscription> SUBSCRIPTION_MAPPER =
            TriggerDeliveryStore::mapSubscription;

    private final JdbcTemplate jdbc;

    public TriggerDeliveryStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insertSubscription(TriggerRecords.Subscription subscription) {
        jdbc.update("""
                INSERT INTO trigger_subscriptions (
                    id, workspace_id, owner_principal_kind, owner_principal_id, event_type,
                    filter_json, handler_kind, action_kind, action_spec, enabled, enabled_since,
                    revision, created_by_principal_kind, created_by_principal_id
                ) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?::jsonb, ?, ?, ?, ?, ?)
                """, subscription.id(), subscription.workspaceId(),
                subscription.ownerPrincipalKind(), subscription.ownerPrincipalId(),
                subscription.eventType().wireName(), TriggerJson.write(subscription.filter()),
                subscription.handlerKind().wireName(), subscription.actionKind().wireName(),
                TriggerJson.write(subscription.actionSpec()), subscription.enabled(),
                TriggerEventStore.timestamp(subscription.enabledSince()), subscription.revision(),
                subscription.createdByPrincipalKind(), subscription.createdByPrincipalId());
    }

    public Optional<TriggerRecords.Subscription> findSubscription(UUID id) {
        return jdbc.query("SELECT * FROM trigger_subscriptions WHERE id = ?",
                SUBSCRIPTION_MAPPER, id).stream().findFirst();
    }

    public List<TriggerRecords.Subscription> findEnabledFor(
            UUID workspaceId, TriggerTypes.EventType type, Instant occurredAt) {
        return jdbc.query("""
                SELECT *
                FROM trigger_subscriptions
                WHERE workspace_id = ?
                  AND event_type = ?
                  AND enabled = TRUE
                  AND enabled_since <= ?
                ORDER BY created_at
                """, SUBSCRIPTION_MAPPER, workspaceId, type.wireName(),
                TriggerEventStore.timestamp(occurredAt));
    }

    public int setEnabled(UUID id, int expectedRevision, boolean enabled, Instant now) {
        return jdbc.update("""
                UPDATE trigger_subscriptions
                SET enabled = ?,
                    enabled_since = CASE WHEN ? THEN ? ELSE enabled_since END,
                    revision = revision + 1,
                    updated_at = ?
                WHERE id = ? AND revision = ?
                """, enabled, enabled, TriggerEventStore.timestamp(now),
                TriggerEventStore.timestamp(now), id, expectedRevision);
    }

    public int cancelPendingForSubscription(UUID subscriptionId, String reason) {
        return jdbc.update("""
                UPDATE trigger_deliveries
                SET status = 'cancelled', last_error = ?, finished_at = NOW(), updated_at = NOW()
                WHERE subscription_id = ? AND status = 'pending'
                """, reason, subscriptionId);
    }

    /**
     * D-2002: disabling an Agent also cancels every queued automation it owns. A subscription is
     * owned by one principal, so the status filter is the only narrowing needed — a lease already
     * claimed is finished by its executor and must not be yanked out from under it.
     */
    public int cancelPendingForAgentOwner(UUID agentPrincipalId, String reason) {
        return jdbc.update("""
                UPDATE trigger_deliveries d
                SET status = 'cancelled', last_error = ?, finished_at = NOW(), updated_at = NOW()
                FROM trigger_subscriptions s
                WHERE d.subscription_id = s.id
                  AND s.owner_principal_kind = 'agent'
                  AND s.owner_principal_id = ?
                  AND d.status = 'pending'
                """, reason, agentPrincipalId);
    }

    /**
     * D-2002: a queued wake whose target participant belongs to the disabled Agent is also stale.
     * The participant id is carried inside the subscription's {@code action_spec}; matching on the
     * JSON key keeps the row shape stable and avoids a second wake table.
     */
    public int cancelPendingWakeForAgent(UUID agentPrincipalId, String reason) {
        return jdbc.update("""
                UPDATE trigger_deliveries d
                SET status = 'cancelled', last_error = ?, finished_at = NOW(), updated_at = NOW()
                FROM trigger_subscriptions s
                WHERE d.subscription_id = s.id
                  AND s.owner_principal_kind = 'agent'
                  AND s.owner_principal_id = ?
                  AND s.action_kind = 'wake_agent'
                  AND s.action_spec ->> 'participantId' IN (
                      SELECT p.id::text FROM session_participants p
                      WHERE p.principal_kind = 'AGENT'
                        AND p.principal_id = ?
                  )
                  AND d.status = 'pending'
                """, reason, agentPrincipalId, agentPrincipalId);
    }

    public int updateActionSpec(UUID subscriptionId, String actionSpecJson) {
        return jdbc.update("""
                UPDATE trigger_subscriptions
                SET action_spec = ?::jsonb, updated_at = NOW()
                WHERE id = ?
                """, actionSpecJson, subscriptionId);
    }

    public void insertDelivery(UUID eventId, TriggerRecords.Subscription subscription) {
        jdbc.update("""
                INSERT INTO trigger_deliveries (
                    id, event_id, subscription_id, handler_kind, action_kind, status,
                    next_attempt_at
                ) VALUES (?, ?, ?, ?, ?, 'pending', NOW())
                ON CONFLICT (subscription_id, event_id) DO NOTHING
                """, UUID.randomUUID(), eventId, subscription.id(),
                subscription.handlerKind().wireName(), subscription.actionKind().wireName());
    }

    /**
     * Claims due deliveries using the database clock for both eligibility and lease expiry.
     * Keeping both decisions on the same clock avoids host/container clock skew.
     */
    public List<TriggerRecords.DeliveryClaim> claimDue(
            String leaseOwner, long leaseMillis, int limit) {
        return claimDue(leaseOwner, leaseMillis, limit, "automation");
    }

    /**
     * task-1913: the decision channel shares the same lease/CAS mechanics as automation, but the
     * worker is a different bean graph ({@code decision} vs {@code automation}). Without a
     * decision-aware claim the {@code decide_on_behalf} rows were never consumed: they stayed
     * {@code pending} forever while the executor was only covered by hand-built tests.
     */
    public List<TriggerRecords.DeliveryClaim> claimDecisionDue(
            String leaseOwner, long leaseMillis, int limit) {
        return claimDue(leaseOwner, leaseMillis, limit, "decision");
    }

    private List<TriggerRecords.DeliveryClaim> claimDue(
            String leaseOwner, long leaseMillis, int limit, String handlerKind) {
        return jdbc.query("""
                WITH picked AS (
                    SELECT id
                    FROM trigger_deliveries
                    WHERE handler_kind = ?
                      AND attempts < ?
                      AND (
                        (status = 'pending' AND next_attempt_at <= CURRENT_TIMESTAMP)
                        OR (status = 'leased' AND lease_expires_at < CURRENT_TIMESTAMP)
                      )
                    ORDER BY next_attempt_at, created_at
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE trigger_deliveries d
                SET status = 'leased',
                    attempts = d.attempts + 1,
                    lease_owner = ?,
                    lease_expires_at =
                        CURRENT_TIMESTAMP + (?::double precision * INTERVAL '1 millisecond'),
                    started_at = COALESCE(d.started_at, CURRENT_TIMESTAMP),
                    updated_at = CURRENT_TIMESTAMP
                FROM picked
                WHERE d.id = picked.id
                RETURNING d.id, d.event_id, d.subscription_id, d.attempts, d.lease_owner
                """, (rs, rowNum) -> new TriggerRecords.DeliveryClaim(
                rs.getObject("id", UUID.class),
                rs.getObject("event_id", UUID.class),
                rs.getObject("subscription_id", UUID.class),
                rs.getInt("attempts"),
                rs.getString("lease_owner")),
                handlerKind, MAX_ATTEMPTS, limit, leaseOwner, leaseMillis);
    }

    public Optional<TriggerRecords.DeliveryContext> loadContext(UUID deliveryId) {
        List<TriggerRecords.DeliveryContext> rows = jdbc.query("""
                SELECT
                    d.id AS d_id, d.event_id AS d_event_id, d.subscription_id AS d_subscription_id,
                    d.attempts AS d_attempts, d.lease_owner AS d_lease_owner,
                    d.lease_expires_at AS d_lease_expires_at,
                    e.id AS event_id, e.event_key, e.type, e.workspace_id AS event_workspace_id,
                    e.source_kind, e.source_id, e.actor_kind, e.actor_id, e.subject_type,
                    e.subject_id, e.subject_revision, e.visibility, e.occurred_at, e.recorded_at,
                    e.payload::text AS payload_json, e.correlation_id, e.causation_event_id,
                    e.root_event_id, e.automation_depth,
                    s.id AS subscription_id, s.workspace_id AS subscription_workspace_id,
                    s.owner_principal_kind, s.owner_principal_id, s.event_type, s.filter_json::text,
                    s.handler_kind, s.action_kind, s.action_spec::text AS action_spec_json,
                    s.enabled, s.enabled_since, s.revision, s.created_by_principal_kind,
                    s.created_by_principal_id
                FROM trigger_deliveries d
                JOIN trigger_events e ON e.id = d.event_id
                JOIN trigger_subscriptions s ON s.id = d.subscription_id
                WHERE d.id = ?
                """, (rs, rowNum) -> new TriggerRecords.DeliveryContext(
                new TriggerRecords.DeliveryClaim(
                        rs.getObject("d_id", UUID.class),
                        rs.getObject("d_event_id", UUID.class),
                        rs.getObject("d_subscription_id", UUID.class),
                        rs.getInt("d_attempts"),
                        rs.getString("d_lease_owner")),
                new TriggerRecords.EventFact(
                        rs.getObject("event_id", UUID.class),
                        rs.getString("event_key"),
                        TriggerTypes.EventType.fromWire(rs.getString("type")),
                        rs.getObject("event_workspace_id", UUID.class),
                        TriggerTypes.SourceKind.fromWire(rs.getString("source_kind")),
                        rs.getString("source_id"),
                        TriggerTypes.ActorKind.fromWire(rs.getString("actor_kind")),
                        rs.getString("actor_id"),
                        rs.getString("subject_type"),
                        rs.getString("subject_id"),
                        rs.getObject("subject_revision", Long.class),
                        TriggerTypes.Visibility.valueOf(rs.getString("visibility").toUpperCase()),
                        TriggerEventStore.instant(rs, "occurred_at"),
                        TriggerEventStore.instant(rs, "recorded_at"),
                        TriggerJson.readObject(rs.getString("payload_json")),
                        rs.getString("correlation_id"),
                        rs.getObject("causation_event_id", UUID.class),
                        rs.getObject("root_event_id", UUID.class),
                        rs.getInt("automation_depth")),
                new TriggerRecords.Subscription(
                        rs.getObject("subscription_id", UUID.class),
                        rs.getObject("subscription_workspace_id", UUID.class),
                        rs.getString("owner_principal_kind"),
                        rs.getObject("owner_principal_id", UUID.class),
                        TriggerTypes.EventType.fromWire(rs.getString("event_type")),
                        TriggerJson.readObject(rs.getString("filter_json")),
                        TriggerTypes.HandlerKind.fromWire(rs.getString("handler_kind")),
                        TriggerTypes.ActionKind.fromWire(rs.getString("action_kind")),
                        TriggerJson.readObject(rs.getString("action_spec_json")),
                        rs.getBoolean("enabled"),
                        TriggerEventStore.instant(rs, "enabled_since"),
                        rs.getInt("revision"),
                        rs.getString("created_by_principal_kind"),
                        rs.getObject("created_by_principal_id", UUID.class)),
                TriggerEventStore.instant(rs, "d_lease_expires_at")), deliveryId);
        return rows.stream().findFirst();
    }

    public boolean markSucceeded(UUID id, String leaseOwner, String resultRef, Instant now) {
        return jdbc.update("""
                UPDATE trigger_deliveries
                SET status = 'succeeded', result_ref = ?, finished_at = ?, updated_at = ?,
                    lease_owner = NULL, lease_expires_at = NULL
                WHERE id = ? AND status = 'leased' AND lease_owner = ?
                """, resultRef, TriggerEventStore.timestamp(now),
                TriggerEventStore.timestamp(now), id, leaseOwner) == 1;
    }

    public boolean markRetry(UUID id, String leaseOwner, String error, Instant nextAttempt) {
        return jdbc.update("""
                UPDATE trigger_deliveries
                SET status = 'pending', lease_owner = NULL, lease_expires_at = NULL,
                    last_error = ?, next_attempt_at = ?, updated_at = NOW()
                WHERE id = ? AND status = 'leased' AND lease_owner = ?
                """, truncate(error), TriggerEventStore.timestamp(nextAttempt), id, leaseOwner) == 1;
    }

    public boolean markDeadLetter(UUID id, String leaseOwner, String error, Instant now) {
        return jdbc.update("""
                UPDATE trigger_deliveries
                SET status = 'dead_letter', last_error = ?, dead_letter_at = ?, finished_at = ?,
                    updated_at = ?, lease_owner = NULL, lease_expires_at = NULL
                WHERE id = ? AND status = 'leased' AND lease_owner = ?
                """, truncate(error), TriggerEventStore.timestamp(now),
                TriggerEventStore.timestamp(now), TriggerEventStore.timestamp(now), id,
                leaseOwner) == 1;
    }

    public boolean markCancelled(UUID id, String leaseOwner, String reason, Instant now) {
        return jdbc.update("""
                UPDATE trigger_deliveries
                SET status = 'cancelled', last_error = ?, finished_at = ?, updated_at = ?,
                    lease_owner = NULL, lease_expires_at = NULL
                WHERE id = ? AND status = 'leased' AND lease_owner = ?
                """, truncate(reason), TriggerEventStore.timestamp(now),
                TriggerEventStore.timestamp(now), id, leaseOwner) == 1;
    }

    public boolean replayDeadLetter(UUID id, Instant now) {
        return jdbc.update("""
                UPDATE trigger_deliveries
                SET status = 'pending', attempts = 0, next_attempt_at = ?,
                    last_error = NULL, dead_letter_at = NULL, lease_owner = NULL,
                    lease_expires_at = NULL, started_at = NULL, finished_at = NULL,
                    result_ref = NULL, updated_at = ?
                WHERE id = ? AND status = 'dead_letter'
                """, TriggerEventStore.timestamp(now), TriggerEventStore.timestamp(now), id) == 1;
    }

    public boolean cancelDelivery(UUID id, String reason, Instant now) {
        return jdbc.update("""
                UPDATE trigger_deliveries
                SET status = 'cancelled', last_error = ?, finished_at = ?, updated_at = ?,
                    lease_owner = NULL, lease_expires_at = NULL
                WHERE id = ? AND status IN ('pending', 'leased')
                """, truncate(reason), TriggerEventStore.timestamp(now),
                TriggerEventStore.timestamp(now), id) == 1;
    }

    public List<TriggerRecords.DeliveryView> recentDeliveries(UUID workspaceId, int limit) {
        return jdbc.query("""
                SELECT d.id, d.event_id, d.subscription_id, d.action_kind, d.status, d.attempts,
                       d.next_attempt_at, d.last_error, d.dead_letter_at, d.lease_owner,
                       d.lease_expires_at, d.result_ref
                FROM trigger_deliveries d
                JOIN trigger_events e ON e.id = d.event_id
                WHERE e.workspace_id = ?
                ORDER BY d.created_at DESC
                LIMIT ?
                """, (rs, rowNum) -> new TriggerRecords.DeliveryView(
                rs.getObject("id", UUID.class),
                rs.getObject("event_id", UUID.class),
                rs.getObject("subscription_id", UUID.class),
                TriggerTypes.ActionKind.fromWire(rs.getString("action_kind")),
                TriggerTypes.DeliveryStatus.valueOf(rs.getString("status").toUpperCase()),
                rs.getInt("attempts"),
                TriggerEventStore.instant(rs, "next_attempt_at"),
                rs.getString("last_error"),
                TriggerEventStore.instant(rs, "dead_letter_at"),
                rs.getString("lease_owner"),
                TriggerEventStore.instant(rs, "lease_expires_at"),
                rs.getString("result_ref")), workspaceId, limit);
    }

    public List<TriggerRecords.SubscriptionView> recentSubscriptions(UUID workspaceId, int limit) {
        return jdbc.query("""
                SELECT id, workspace_id, owner_principal_kind, owner_principal_id, event_type,
                       action_kind, enabled, revision, filter_json::text AS filter_json
                FROM trigger_subscriptions
                WHERE workspace_id = ?
                ORDER BY created_at DESC
                LIMIT ?
                """, (rs, rowNum) -> {
            var filter = TriggerJson.readObject(rs.getString("filter_json"));
            List<String> keys = new java.util.ArrayList<>();
            filter.propertyNames().forEach(keys::add);
            return new TriggerRecords.SubscriptionView(
                    rs.getObject("id", UUID.class),
                    rs.getObject("workspace_id", UUID.class),
                    rs.getString("owner_principal_kind"),
                    rs.getObject("owner_principal_id", UUID.class),
                    TriggerTypes.EventType.fromWire(rs.getString("event_type")),
                    TriggerTypes.ActionKind.fromWire(rs.getString("action_kind")),
                    rs.getBoolean("enabled"),
                    rs.getInt("revision"),
                    List.copyOf(keys));
        }, workspaceId, limit);
    }

    private static TriggerRecords.Subscription mapSubscription(ResultSet rs, int rowNum)
            throws SQLException {
        return new TriggerRecords.Subscription(
                rs.getObject("id", UUID.class),
                rs.getObject("workspace_id", UUID.class),
                rs.getString("owner_principal_kind"),
                rs.getObject("owner_principal_id", UUID.class),
                TriggerTypes.EventType.fromWire(rs.getString("event_type")),
                TriggerJson.readObject(rs.getString("filter_json")),
                TriggerTypes.HandlerKind.fromWire(rs.getString("handler_kind")),
                TriggerTypes.ActionKind.fromWire(rs.getString("action_kind")),
                TriggerJson.readObject(rs.getString("action_spec")),
                rs.getBoolean("enabled"),
                TriggerEventStore.instant(rs, "enabled_since"),
                rs.getInt("revision"),
                rs.getString("created_by_principal_kind"),
                rs.getObject("created_by_principal_id", UUID.class));
    }

    private static String truncate(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= 1000 ? error : error.substring(0, 1000);
    }
}
