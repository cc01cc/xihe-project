package com.cc01cc.p.xihe.cp.service.principal;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.repository.AgentPrincipalRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * D-2002: the single "may this Agent act now?" admission.
 *
 * <p>{@code AgentPrincipalService#requireActivePrincipal} predated this card and only checked
 * {@code disabled_at}; lifecycle disable also has to stop every runtime side effect. Every new
 * admission site calls this guard, while the existing service delegate stays for compatibility.
 */
@Service
public class AgentAvailabilityGuard {

    private final AgentPrincipalRepository principals;

    public AgentAvailabilityGuard(AgentPrincipalRepository principals) {
        this.principals = principals;
    }

    public AgentPrincipal requireActive(UUID principalId) {
        AgentPrincipal principal = principals.findById(principalId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND,
                        "AGENT_PRINCIPAL_NOT_FOUND", "Agent principal not found"));
        if (principal.getDisabledAt() != null) {
            throw new CpApiException(HttpStatus.CONFLICT,
                    "AGENT_PRINCIPAL_DISABLED", "Agent principal is disabled");
        }
        return principal;
    }

    public void requireActiveBinding(UUID principalId, UUID workspaceId) {
        requireActive(principalId);
    }
}
