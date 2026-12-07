package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.trigger.HumanNotificationStore;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

/**
 * The Agent slice's only window into the human-notification store.
 *
 * <p>The guard used to take {@link HumanNotificationStore} directly, which made every Agent read
 * depend on the trigger slice. The durable notice is written after the guard's own audit row, so
 * the guard only needs one call: "record this access for this human". The port keeps that
 * dependency pointing trigger-ward instead of creating an agent -> trigger slice edge.</p>
 */
public interface OwnerAccessNoticePort {

    void recordOwnerAccess(UUID auditLogId, UUID recipientUserId, String notificationType,
                           UUID actorUserId, UUID agentPrincipalId, String resourceType,
                           String resourceId, String reason, Instant accessedAt);

    @Component
    final class HumanNotificationStoreAdapter implements OwnerAccessNoticePort {

        private final HumanNotificationStore notifications;

        public HumanNotificationStoreAdapter(HumanNotificationStore notifications) {
            this.notifications = notifications;
        }

        @Override
        public void recordOwnerAccess(UUID auditLogId, UUID recipientUserId, String notificationType,
                                      UUID actorUserId, UUID agentPrincipalId, String resourceType,
                                      String resourceId, String reason, Instant accessedAt) {
            notifications.insertSecurityAccess(auditLogId, recipientUserId, notificationType,
                    actorUserId, agentPrincipalId, resourceType, resourceId, reason, accessedAt);
        }
    }
}
