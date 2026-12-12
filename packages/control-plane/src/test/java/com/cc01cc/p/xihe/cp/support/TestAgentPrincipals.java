package com.cc01cc.p.xihe.cp.support;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import java.util.Objects;
import java.util.UUID;

public final class TestAgentPrincipals {
    private TestAgentPrincipals() {
    }
    public static AgentPrincipal newAgentPrincipal(UUID ownerUserId) {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setAgentOwnerUserId(requireOwner(ownerUserId));
        return principal;
    }
    public static AgentPrincipal newUserAgentPrincipal(UUID ownerUserId) {
        return newAgentPrincipal(ownerUserId);
    }
    public static AgentPrincipal newAgentPrincipalWithId(UUID ownerUserId) {
        AgentPrincipal principal = newAgentPrincipal(ownerUserId);
        principal.setId(UUID.randomUUID());
        return principal;
    }
    public static AgentPrincipal newUserAgentPrincipalWithId(UUID ownerUserId) {
        return newAgentPrincipalWithId(ownerUserId);
    }
    public static AgentPrincipal newPresetGuardPrincipal(UUID ownerUserId, String presetId) {
        AgentPrincipal principal = newAgentPrincipal(ownerUserId);
        principal.setOrigin(AgentPrincipal.ORIGIN_SYSTEM_PRESET);
        principal.setPresetId(presetId);
        return principal;
    }
    public static AgentPrincipal newOwnerlessAgentPrincipalForNegativeCase() {
        return new AgentPrincipal();
    }
    private static UUID requireOwner(UUID ownerUserId) {
        Objects.requireNonNull(ownerUserId,
                "test principal requires an ACTIVE human owner; use "
                        + "newOwnerlessAgentPrincipalForNegativeCase() for the explicit negative case");
        return ownerUserId;
    }
}
