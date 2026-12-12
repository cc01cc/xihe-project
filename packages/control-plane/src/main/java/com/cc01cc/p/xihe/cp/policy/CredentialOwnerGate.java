package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.util.UUID;

@Service
public class CredentialOwnerGate {
    private final AuthzContext authzContext;
    private final WorkspaceService workspaceService;
    public CredentialOwnerGate(AuthzContext authzContext, WorkspaceService workspaceService) {
        this.authzContext = authzContext;
        this.workspaceService = workspaceService;
    }
    public void requireVisible(UUID actorId, Credential credential) {
        requireVisible(actorId, credential.getOwnerType(), credential.getOwnerId());
    }
    public void requireVisible(UUID actorId, String ownerType, String ownerId) {
        if ("USER".equals(ownerType)) {
            if (ownerId == null || !ownerId.equalsIgnoreCase(actorId.toString())) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "Only the caller's own USER credentials are visible here");
            }
            return;
        }
        if (Credential.OWNER_INSTANCE.equals(ownerType)) {
            if (!authzContext.capabilitiesFor(actorId)
                    .holdsCapability(PermissionAtomCatalog.CAP_INSTANCE_ADMIN, null)) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "Instance administration is required for INSTANCE-owned credentials");
            }
            return;
        }
        if (ownerId == null || !workspaceService.isWorkspaceMember(ownerId, actorId.toString())) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Workspace membership is required");
        }
    }
}
