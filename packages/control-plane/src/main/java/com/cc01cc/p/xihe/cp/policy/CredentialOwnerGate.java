package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * The single ownership authority for the credential read faces.
 *
 * <p>Each read face asks a different question, and a per-face gate is how one UI page ends up with
 * one face returning 200 and its neighbour 403 for the same credential row. The rule is therefore:
 * every credential face requires <b>both</b> gates — the face's own atom gate and this ownership
 * gate — and the stricter one wins.</p>
 *
 * <p>The ownership gate is deliberately <b>not</b> bypassable by {@code cap:instance:admin}: an
 * instance administrator may read INSTANCE-owned rows (that is what the INSTANCE branch is for), but
 * no administrator may read another user's USER-owned row or a workspace row it is not a member of.
 * Any bypass is exactly how "one 200, one 403" comes back.</p>
 *
 * <p>The atom gate stays in the caller (each caller keeps its own action class: {@code
 * credential_manage@credential:<id>} for references/events/bindings, {@code
 * credential_reveal@credential:<id>} for reveal). Callers apply atom-then-ownership or
 * ownership-then-atom as their failure contract requires, but both must pass.</p>
 */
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

    /**
     * Three branches, USER / INSTANCE / WORKSPACE. INSTANCE authority comes from the capability atom,
     * so a custom role carrying the atom works and a role <em>named</em> admin does not.
     */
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
