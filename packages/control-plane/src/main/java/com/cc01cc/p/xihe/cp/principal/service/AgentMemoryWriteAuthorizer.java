package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;

@Component
public class AgentMemoryWriteAuthorizer {
    private final RequesterAuthority requesterAuthority;
    private final AgentPrincipalService agentPrincipalService;
    private final AuditLogger auditLogger;
    public AgentMemoryWriteAuthorizer(RequesterAuthority requesterAuthority,
                                      AgentPrincipalService agentPrincipalService,
                                      AuditLogger auditLogger) {
        this.requesterAuthority = requesterAuthority;
        this.agentPrincipalService = agentPrincipalService;
        this.auditLogger = auditLogger;
    }
    @Transactional
    public void require(UUID workspace, UUID principal) {
        String actor = TenantContext.getUserId();
        if (actor == null || actor.isBlank()) {
            throw new CpApiException(HttpStatus.UNAUTHORIZED, "AUTHORIZATION_REQUIRED",
                    "Authentication required");
        }
        UUID subject = requesterAuthority.currentSubjectId();
        boolean any = subject != null && requesterAuthority.holdsActionAtom(subject,
                ToolFaceRegistry.ACTION_MEMORY_WRITE, workspace);
        if (!any) {
            boolean self = subject != null
                    && requesterAuthority.holdsActionAtom(subject,
                            ToolFaceRegistry.ACTION_MEMORY_WRITE_SELF, workspace)
                    && agentPrincipalService.isCreatedBy(principal, subject);
            if (!self) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "MEMORY_WRITE or MEMORY_WRITE_SELF (for a principal you created) is required "
                                + "to write agent memory in this workspace");
            }
            auditSelfHit(workspace, principal, subject);
        }
        boolean visible = agentPrincipalService.listWorkspaceAgents(actor, workspace).stream()
                .anyMatch(view -> view.principalId().equals(principal));
        if (!visible) {
            throw new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                    "Agent principal not found");
        }
    }
    private void auditSelfHit(UUID workspace, UUID principal, UUID subject) {
        String sources = String.join(",",
                requesterAuthority.atomSources(subject, ToolFaceRegistry.ACTION_MEMORY_WRITE_SELF,
                        workspace));
        auditLogger.recordDurableChange(subject.toString(), workspace.toString(),
                "authorization_atom_hit", "agent_principal", principal.toString(),
                "atom=MEMORY_WRITE_SELF grantSource=" + (sources.isEmpty() ? "unknown" : sources)
                        + " createdBy=" + subject);
    }
}
