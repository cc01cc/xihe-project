package com.cc01cc.p.xihe.cp.skill;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.util.UUID;

@Service
public class SkillAccessGuard {
    private final WorkspaceService workspaceService;
    private final com.cc01cc.p.xihe.cp.policy.RequesterAuthority requesterAuthority;
    public SkillAccessGuard(WorkspaceService workspaceService,
                            com.cc01cc.p.xihe.cp.policy.RequesterAuthority requesterAuthority) {
        this.workspaceService = workspaceService;
        this.requesterAuthority = requesterAuthority;
    }
    public String requireActor() {
        String actor = TenantContext.getUserId();
        if (actor == null || actor.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
        return actor;
    }
    public boolean canManageInstanceLibrary() {
        String actor = TenantContext.getUserId();
        if (actor == null || actor.isBlank()) {
            return false;
        }
        try {
            return requesterAuthority.holdsActionAtom(UUID.fromString(actor),
                    com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry.ACTION_MANAGE_SKILL_LIBRARY, null);
        } catch (IllegalArgumentException invalidSubject) {
            return false;
        }
    }
    public boolean canSeeWorkspace(UUID workspaceId) {
        return workspaceId != null
                && workspaceService.resolveWorkspaceRole(workspaceId.toString(), requireActor()) != null;
    }
    public boolean isPersonalOwner(UUID ownerUserId) {
        return ownerUserId != null && ownerUserId.toString().equals(TenantContext.getUserId());
    }
    public boolean canWritePersonalLibrary() {
        String actor = TenantContext.getUserId();
        if (actor == null || actor.isBlank()) {
            return false;
        }
        try {
            return requesterAuthority.holdsActionAtom(UUID.fromString(actor),
                    com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry.ACTION_MANAGE_PERSONAL_SKILLS, null);
        } catch (IllegalArgumentException invalidSubject) {
            return false;
        }
    }
    public boolean canManageWorkspace(UUID workspaceId) {
        return workspaceId != null && com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole.canManage(
                workspaceService.resolveWorkspaceRole(workspaceId.toString(), requireActor()));
    }
    public boolean canWriteDefinitionScope(String definitionScopeType, UUID definitionScopeId) {
        if (Skill.DEFINITION_SCOPE_INSTANCE.equals(definitionScopeType)) {
            return canManageInstanceLibrary();
        }
        if (Skill.DEFINITION_SCOPE_USER.equals(definitionScopeType)) {
            if (canWritePersonalLibrary()) {
                return true;
            }
            logPersonalWriteDenied();
            return false;
        }
        return canManageInstanceLibrary() || canManageWorkspace(definitionScopeId);
    }
    private void logPersonalWriteDenied() {
        String actor = TenantContext.getUserId();
        UUID subject = null;
        if (actor != null && !actor.isBlank()) {
            try {
                subject = UUID.fromString(actor);
            } catch (IllegalArgumentException notAnUuid) {
                subject = null;
            }
        }
        requesterAuthority.logActionAtomDenied(
                com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry.ACTION_MANAGE_PERSONAL_SKILLS,
                subject, null);
    }
}
