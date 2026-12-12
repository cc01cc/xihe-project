package com.cc01cc.p.xihe.cp.provider;

import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnectionAudit;
import com.cc01cc.p.xihe.cp.provider.repository.ProviderConnectionAuditRepository;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;

/** Provider-connection audit-row writer for create/update/delete/verification paths. */
final class ProviderConnectionAuditWriter {
    private final ProviderConnectionAuditRepository auditRepository;
    private final ProviderCredentialAccess credentialAccess;
    private final com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService instanceIdentity;

    ProviderConnectionAuditWriter(ProviderConnectionAuditRepository auditRepository,
                                  ProviderCredentialAccess credentialAccess,
                                  com.cc01cc.p.xihe.cp.auth.service.InstanceIdentityService instanceIdentity) {
        this.auditRepository = auditRepository;
        this.credentialAccess = credentialAccess;
        this.instanceIdentity = instanceIdentity;
    }

    void audit(ProviderConnection connection, String action, String fromStatus, String toStatus) {
        ProviderConnectionAudit entry = new ProviderConnectionAudit();
        entry.setId(UUID.randomUUID());
        entry.setProviderConnectionId(connection.getId().toString());
        entry.setOwnerType(connection.getOwnerType());
        entry.setOwnerId(connection.getOwnerId());
        entry.setSource(connection.getOwnerType());
        entry.setProviderId(connection.getProviderId());
        entry.setAction(action);
        String changedBy = TenantContext.getUserId();
        entry.setChangedBy(changedBy == null || changedBy.isBlank() ? "internal-service" : changedBy);
        entry.setFromStatus(fromStatus);
        entry.setToStatus(toStatus);
        entry.setCredentialPresent(credentialAccess.isUsable(connection.getCredentialId()));
        entry.setCredentialLast4(null);
        entry.setConnectionRevision(connection.getRevision());
        auditRepository.save(entry);
    }

    @Transactional
    void recordConsumptionAudit(ProviderConnection connection, String userId, String workspaceId) {
        if (!ProviderConnection.OWNER_INSTANCE.equals(connection.getOwnerType())
                || !instanceIdentity.isInstanceOwnerId(connection.getOwnerId())) {
            return;
        }
        ProviderConnectionAudit entry = new ProviderConnectionAudit();
        entry.setId(UUID.randomUUID());
        entry.setProviderConnectionId(connection.getId().toString());
        entry.setOwnerType(connection.getOwnerType());
        entry.setOwnerId(connection.getOwnerId());
        entry.setSource(ProviderConnection.OWNER_INSTANCE);
        entry.setProviderId(connection.getProviderId());
        entry.setAction("LEASED");
        entry.setChangedBy(userId == null || userId.isBlank() ? "internal-service" : userId);
        entry.setFromStatus(null);
        entry.setToStatus(null);
        entry.setCredentialPresent(credentialAccess.isUsable(connection.getCredentialId()));
        entry.setCredentialLast4(null);
        entry.setConsumerUserId(userId == null || userId.isBlank() ? null : userId);
        entry.setConsumerWorkspaceId(workspaceId == null || workspaceId.isBlank() ? null : workspaceId);
        entry.setConnectionRevision(connection.getRevision());
        auditRepository.save(entry);
    }
}
