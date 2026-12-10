package com.cc01cc.p.xihe.cp.support;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;

import java.util.Objects;
import java.util.UUID;

/** Small constructors for principal fixtures; V247 makes the Agent Owner mandatory. */
public final class TestAgentPrincipals {

    private TestAgentPrincipals() {
    }

    /** An ordinary organization-member principal owned by the given ACTIVE human. */
    public static AgentPrincipal newAgentPrincipal(UUID ownerUserId) {
        AgentPrincipal principal = new AgentPrincipal();
        principal.setAgentOwnerUserId(requireOwner(ownerUserId));
        return principal;
    }

    /** Compatibility name used by older fixtures; it creates an owned ordinary member. */
    public static AgentPrincipal newUserAgentPrincipal(UUID ownerUserId) {
        return newAgentPrincipal(ownerUserId);
    }

    /** Convenience for the common constructor + id shape used by fixtures. */
    public static AgentPrincipal newAgentPrincipalWithId(UUID ownerUserId) {
        AgentPrincipal principal = newAgentPrincipal(ownerUserId);
        principal.setId(UUID.randomUUID());
        return principal;
    }

    /** An owned variant without the extra principal id. */
    public static AgentPrincipal newUserAgentPrincipalWithId(UUID ownerUserId) {
        return newAgentPrincipalWithId(ownerUserId);
    }

    /** A preset-guard literal: origin = SYSTEM_PRESET plus its preset id. */
    public static AgentPrincipal newPresetGuardPrincipal(UUID ownerUserId, String presetId) {
        AgentPrincipal principal = newAgentPrincipal(ownerUserId);
        principal.setOrigin(AgentPrincipal.ORIGIN_SYSTEM_PRESET);
        principal.setPresetId(presetId);
        return principal;
    }

    /**
     * The explicit negative fixture: no owner at all.
     *
     * <p>Use only where the test asserts that a missing owner is refused; never as a
     * convenient default.</p>
     */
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
