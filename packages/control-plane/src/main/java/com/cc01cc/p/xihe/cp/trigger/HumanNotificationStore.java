package com.cc01cc.p.xihe.cp.trigger;

import com.cc01cc.p.xihe.cp.event.TriggerEventStore;
import com.cc01cc.p.xihe.cp.event.TriggerRecords;
import com.cc01cc.p.xihe.cp.event.UserChannelPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Durable notify_human rows plus the narrow source-readability facts used by the resolver. */
@Repository
public class HumanNotificationStore {

    private static final Logger logger = LoggerFactory.getLogger(HumanNotificationStore.class);

    private final JdbcTemplate jdbc;
    private final UserChannelPort userChannel;

    public HumanNotificationStore(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    @Autowired
    public HumanNotificationStore(JdbcTemplate jdbc, UserChannelPort userChannel) {
        this.jdbc = jdbc;
        this.userChannel = userChannel;
    }

    public UUID insertOrGet(UUID workspaceId, UUID recipientUserId, UUID sourceEventId,
                            UUID deliveryId, String title, String body) {
        List<UUID> ids = jdbc.query("""
                INSERT INTO human_notifications (
                    id, workspace_id, recipient_user_id, source_event_id, delivery_id, title, body
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (delivery_id, recipient_user_id) DO UPDATE
                    SET title = human_notifications.title
                RETURNING id
                """, (rs, rowNum) -> rs.getObject("id", UUID.class),
                UUID.randomUUID(), workspaceId, recipientUserId, sourceEventId, deliveryId,
                title, body);
        return ids.getFirst();
    }

    public UUID insertSecurityAccess(UUID auditLogId, UUID recipientUserId,
                                     String notificationType, UUID actorUserId,
                                     UUID agentPrincipalId, String resourceType,
                                     String resourceId, String reason, Instant accessedAt) {
        List<UUID> inserted = jdbc.query("""
                INSERT INTO human_notifications (
                    id, recipient_user_id, notification_type, audit_log_id, actor_user_id,
                    agent_principal_id, security_resource_type, security_resource_id, reason,
                    accessed_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (audit_log_id, recipient_user_id) WHERE audit_log_id IS NOT NULL
                    DO NOTHING
                RETURNING id
                """, (rs, rowNum) -> rs.getObject("id", UUID.class),
                UUID.randomUUID(), recipientUserId, notificationType, auditLogId, actorUserId,
                agentPrincipalId, resourceType, resourceId, reason, Timestamp.from(accessedAt));
        if (!inserted.isEmpty()) {
            UUID notificationId = inserted.getFirst();
            publishAfterCommit(recipientUserId, notificationId);
            return notificationId;
        }
        return jdbc.queryForObject("""
                SELECT id
                FROM human_notifications
                WHERE audit_log_id = ? AND recipient_user_id = ?
                """, UUID.class, auditLogId, recipientUserId);
    }

    private void publishAfterCommit(UUID recipientUserId, UUID notificationId) {
        if (userChannel == null) {
            return;
        }
        Runnable push = () -> {
            try {
                userChannel.securityNoticeCreated(recipientUserId.toString(), notificationId);
            } catch (RuntimeException failure) {
                logger.warn("[SECURITY] event=security_notice_hint_failed notificationId={} "
                                + "failureType={}", notificationId, failure.getClass().getSimpleName());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    push.run();
                }
            });
            return;
        }
        push.run();
    }

    public List<SecurityAccessRow> securityAccessPage(
            UUID recipientUserId, boolean unreadOnly, SecurityAccessCursor cursor,
            int limit) {
        String unreadPredicate = unreadOnly ? "AND read_at IS NULL" : "";
        String cursorPredicate = cursor == null
                ? ""
                : "AND (accessed_at < ? OR (accessed_at = ? AND id < ?))";
        String sql = """
                SELECT id, notification_type, actor_user_id, agent_principal_id,
                       security_resource_type, security_resource_id, reason, accessed_at, read_at
                FROM human_notifications
                WHERE recipient_user_id = ?
                  AND audit_log_id IS NOT NULL
                """
                + unreadPredicate + "\n" + cursorPredicate + """
                ORDER BY accessed_at DESC, id DESC
                LIMIT ?
                """;
        List<Object> args = new java.util.ArrayList<>();
        args.add(recipientUserId);
        if (cursor != null) {
            Timestamp cursorTimestamp = Timestamp.from(cursor.accessedAt());
            args.add(cursorTimestamp);
            args.add(cursorTimestamp);
            args.add(cursor.id());
        }
        args.add(limit);
        return jdbc.query(sql, (rs, rowNum) -> new SecurityAccessRow(
                rs.getObject("id", UUID.class),
                rs.getString("notification_type"),
                rs.getObject("actor_user_id", UUID.class),
                rs.getObject("agent_principal_id", UUID.class),
                rs.getString("security_resource_type"),
                rs.getString("security_resource_id"),
                rs.getString("reason"),
                TriggerEventStore.instant(rs, "accessed_at"),
                TriggerEventStore.instant(rs, "read_at")), args.toArray());
    }

    public int unreadSecurityAccessCount(UUID recipientUserId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM human_notifications
                WHERE recipient_user_id = ?
                  AND audit_log_id IS NOT NULL
                  AND read_at IS NULL
                """, Integer.class, recipientUserId);
        return count == null ? 0 : count;
    }

    public boolean markSecurityAccessRead(UUID notificationId, UUID recipientUserId) {
        return !jdbc.query("""
                UPDATE human_notifications
                SET read_at = COALESCE(read_at, NOW())
                WHERE id = ?
                  AND recipient_user_id = ?
                  AND audit_log_id IS NOT NULL
                RETURNING id
                """, (rs, rowNum) -> rs.getObject("id", UUID.class),
                notificationId, recipientUserId).isEmpty();
    }

    public record SecurityAccessRow(
            UUID id,
            String notificationType,
            UUID actorUserId,
            UUID agentPrincipalId,
            String resourceType,
            String resourceId,
            String reason,
            Instant accessedAt,
            Instant readAt) {
    }

    public record SecurityAccessCursor(Instant accessedAt, UUID id) {
    }

    public boolean activeUser(UUID userId) {
        Boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM users
                    WHERE id = ? AND status = 'ACTIVE' AND deleted_at IS NULL
                )
                """, Boolean.class, userId);
        return Boolean.TRUE.equals(exists);
    }

    public boolean activeAgent(UUID workspaceId, UUID principalId) {
        Boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM workspace_agents wa
                    JOIN agent_principals ap ON ap.id = wa.principal_id
                    WHERE wa.workspace_id = ? AND wa.principal_id = ? AND ap.disabled_at IS NULL
                )
                """, Boolean.class, workspaceId, principalId);
        return Boolean.TRUE.equals(exists);
    }

    public boolean workspaceMember(UUID workspaceId, UUID userId) {
        Boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM grant_preset_bindings b
                    WHERE b.subject_type = 'user'
                      AND b.subject_id = ?
                      AND b.scope_type = 'workspace'
                      AND b.scope_id = ?
                )
                """, Boolean.class, userId, workspaceId);
        return Boolean.TRUE.equals(exists);
    }

    public boolean sessionReadableByUser(UUID sessionId, UUID userId) {
        Boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM sessions s
                    WHERE s.id = ?
                      AND (
                        s.user_id = ?
                        OR EXISTS (
                            SELECT 1 FROM session_participants p
                            WHERE p.session_id = s.id
                              AND p.principal_kind = 'HUMAN'
                              AND p.principal_id = ?
                              AND p.disabled_at IS NULL
                        )
                      )
                )
                """, Boolean.class, sessionId, userId, userId);
        return Boolean.TRUE.equals(exists);
    }

    public boolean sessionReadableByAgent(UUID sessionId, UUID principalId) {
        Boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM session_participants p
                    WHERE p.session_id = ?
                      AND p.principal_kind = 'AGENT'
                      AND p.principal_id = ?
                      AND p.disabled_at IS NULL
                )
                """, Boolean.class, sessionId, principalId);
        return Boolean.TRUE.equals(exists);
    }

    public List<UUID> humanSessionParticipants(UUID sessionId) {
        return jdbc.query("""
                SELECT principal_id
                FROM session_participants
                WHERE session_id = ?
                  AND principal_kind = 'HUMAN'
                  AND disabled_at IS NULL
                ORDER BY order_index
                """, (rs, rowNum) -> rs.getObject("principal_id", UUID.class), sessionId);
    }

    public List<UUID> notificationsFor(UUID deliveryId) {
        return jdbc.query("""
                SELECT id FROM human_notifications WHERE delivery_id = ? ORDER BY created_at
                """, (rs, rowNum) -> rs.getObject("id", UUID.class), deliveryId);
    }

    public Instant createdAt(UUID notificationId) {
        return jdbc.queryForObject("SELECT created_at FROM human_notifications WHERE id = ?",
                (rs, rowNum) -> TriggerEventStore.instant(rs, "created_at"), notificationId);
    }

    public List<TriggerRecords.HumanNotificationView> recent(UUID workspaceId, int limit) {
        return jdbc.query("""
                SELECT id, recipient_user_id, delivery_id, title, created_at, read_at
                FROM human_notifications
                WHERE workspace_id = ?
                ORDER BY created_at DESC
                LIMIT ?
                """, (rs, rowNum) -> new TriggerRecords.HumanNotificationView(
                rs.getObject("id", UUID.class),
                rs.getObject("recipient_user_id", UUID.class),
                rs.getObject("delivery_id", UUID.class),
                rs.getString("title"),
                TriggerEventStore.instant(rs, "created_at"),
                TriggerEventStore.instant(rs, "read_at")), workspaceId, limit);
    }
}
