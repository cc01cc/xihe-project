package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.trigger.HumanNotificationStore;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.UUID;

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
