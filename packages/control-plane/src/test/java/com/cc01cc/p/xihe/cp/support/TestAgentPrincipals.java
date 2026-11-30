package com.cc01cc.p.xihe.cp.support;

import com.cc01cc.p.xihe.cp.entity.AgentPrincipal;

import java.util.UUID;

/** Small constructors for principal fixtures; organization membership has no ownership column. */
public final class TestAgentPrincipals {

    private TestAgentPrincipals() {
    }

    /** An ordinary organization-member principal. */
    public static AgentPrincipal newAgentPrincipal() {
        return new AgentPrincipal();
    }

    /** Compatibility name used by older fixtures; it creates an ordinary member now. */
    public static AgentPrincipal newUserAgentPrincipal() {
        return newAgentPrincipal();
    }

    /** Convenience for the common {@code constructor + id} shape used by fixtures. */
    public static AgentPrincipal newAgentPrincipalWithId() {
        AgentPrincipal principal = newAgentPrincipal();
        principal.setId(UUID.randomUUID());
        return principal;
    }

    public static AgentPrincipal newUserAgentPrincipalWithId() {
        return newAgentPrincipalWithId();
    }

    /** A preset-guard literal: {@code origin = SYSTEM_PRESET} plus its preset id. */
    public static AgentPrincipal newPresetGuardPrincipal(String presetId) {
        AgentPrincipal principal = newAgentPrincipal();
        principal.setOrigin(AgentPrincipal.ORIGIN_SYSTEM_PRESET);
        principal.setPresetId(presetId);
        return principal;
    }
}
