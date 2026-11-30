package com.cc01cc.p.xihe.cp.policy;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * PLAN-0622 M1.4 (design §2, K2): the agent-principal credential arm as a pure decision.
 *
 * <p>task-1659: an agent principal may hold {@code credential_use}, but only as an exact
 * {@code credential:<uuid>} atom. This class answers one question — "does this cap cover this
 * credential?" — and it deliberately refuses to interpret {@code credential:*}, a bare
 * {@code *}, a malformed resource or a missing resource as an agent authorization. Those forms
 * stay valid as human/admin ceilings, but an agent cap must name the one credential it may use;
 * anything wider fails closed here.</p>
 *
 * <p>A cap that is {@code null}, not an array, or that has no exact {@code credential_use} atom
 * for the requested id answers {@code false}. The caller
 * ({@code ProviderCredentialAccess#requireUsableForAgentPrincipal}) still applies the ownership /
 * borrowing veto, so an exact binding never becomes a license to spend another account's or
 * another workspace's key. The invariant is pinned by {@code policy/CredentialUseCapTest} and
 * {@code policy/AgentCredentialAtomForbiddenTest}.</p>
 */
public final class CredentialUseCap {

    private CredentialUseCap() {
    }

    /** True when {@code cap} carries an exact {@code credential_use@credential:<id>} atom. */
    public static boolean grants(JsonNode cap, String credentialId) {
        if (cap == null || credentialId == null || credentialId.isBlank() || !cap.isArray()) {
            return false;
        }
        String resource = ToolFaceRegistry.CREDENTIAL_RESOURCE_PREFIX + credentialId;
        for (JsonNode atom : cap) {
            if (atom == null || !atom.isObject()) {
                continue;
            }
            String actionClass = atom.path("actionClass").asText(null);
            if (!ToolFaceRegistry.ACTION_CREDENTIAL_USE.equals(AtomNames.bare(actionClass))) {
                continue;
            }
            String ceiling = atom.hasNonNull("resource")
                    ? atom.get("resource").asText()
                    : null;
            // task-1659: only an exact credential resource authorizes an agent. A wildcard is a
            // human-facing ceiling and must not be reinterpreted here.
            if (ToolFaceRegistry.isConcreteCredentialResource(ceiling)
                    && ceiling.equals(resource)) {
                return true;
            }
        }
        return false;
    }
}
