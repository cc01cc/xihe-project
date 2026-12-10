package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetAtom;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetAtomRepository;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The gates that decide whether a <b>set of role atoms</b> may be written, evaluated from the
 * catalog rather than from a hand-maintained list.
 *
 * <p>PLAN-0673 M1 (privilege escalation): two write paths must agree on the same rules —</p>
 *
 * <ol>
 *   <li><b>role definition update</b> ({@code GrantPresetAdminService}) — a shared role bound in several
 *       scopes must not gain an atom in a scope its author cannot reach;</li>
 *   <li><b>agent role binding</b> ({@code AgentPrincipalPresetBindingService}) — forbidden atoms and
 *       the principal's workspace cap are independent hard gates.</li>
 * </ol>
 *
 * <p>Both gates stay <b>409</b> and never depend on which subset the caller happens to hold: a
 * definition that an agent may never carry is rejected even for a caller holding
 * {@code GRANT_ANY_ATOM} (that bypass only skips the subset judgement, see
 * {@link GrantabilityGuard#assertGrantable}).</p>
 *
 * @author PLAN-0673 M1
 */
@Component
public class AgentBindingAtomPolicy {

    private static final Logger logger = LoggerFactory.getLogger(AgentBindingAtomPolicy.class);

    private final GrantPresetAtomRepository permissions;
    private final GrantabilityGuard grantability;
    private final CapResolver caps;

    public AgentBindingAtomPolicy(GrantPresetAtomRepository permissions,
                                  GrantabilityGuard grantability,
                                  CapResolver caps) {
        this.permissions = permissions;
        this.grantability = grantability;
        this.caps = caps;
    }

    /** Validate the prospective permission rows (before they have replaced the persisted role). */
    public void assertAgentBindable(Collection<GrantPresetAtom> prospective) {
        List<String> violations = agentBindingViolations(prospective);
        if (!violations.isEmpty()) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_PRINCIPAL_FORBIDDEN_ATOMS",
                    "role carries atoms an agent principal may never hold: "
                            + String.join(",", violations));
        }
    }

    /**
     * Read-side twin of {@link #assertAgentBindable(Collection)}, used to keep role pickers from
     * offering a candidate that the bind write will reject. It deliberately uses the same rows and
     * the same resource-aware vocabulary as the hard gate.
     */
    public boolean canBindToAgentPrincipal(Collection<GrantPresetAtom> prospective) {
        return agentBindingViolations(prospective).isEmpty();
    }

    /**
     * The authoritative agent-credential rule: `credential_use` is the one credential atom an agent
     * may hold, but only with an exact `credential:<uuid>` resource. A broad credential ceiling is
     * valid for a human/admin role; it is not a valid agent holding, even if the lease layer would
     * fail closed later.
     */
    private static List<String> agentBindingViolations(Collection<GrantPresetAtom> prospective) {
        if (prospective == null || prospective.isEmpty()) {
            return List.of();
        }
        Set<String> forbidden = PermissionAtomCatalog.agentPrincipalForbiddenAtoms();
        Set<String> violations = new LinkedHashSet<>();
        for (GrantPresetAtom row : prospective) {
            if (row == null) {
                continue;
            }
            String action = canonicalAction(row.actionClass());
            if (action == null) {
                continue;
            }
            if (forbidden.contains(action)) {
                violations.add(action);
                continue;
            }
            if (ToolFaceRegistry.ACTION_CREDENTIAL_USE.equals(AtomNames.bare(action))
                    && !ToolFaceRegistry.isConcreteCredentialResource(row.resourcePattern())) {
                violations.add(action + " (resource must be exact credential:<uuid>)");
            }
        }
        return violations.stream().sorted().toList();
    }

    /** Validate a prospective permission set against a workspace cap. */
    public void assertWithinCap(UUID principalId, Collection<GrantPresetAtom> prospective,
                                UUID workspaceId) {
        if (workspaceId == null) {
            return;
        }
        Set<String> exceeding = exceeding(prospective, caps.resolveCapFor(principalId, workspaceId));
        if (!exceeding.isEmpty()) {
            throw new CpApiException(HttpStatus.CONFLICT, "ROLE_BINDING_EXCEEDS_CAP",
                    "role atoms exceed the agent's workspace cap: " + String.join(",", exceeding));
        }
    }

    /**
     * Hard gate: an agent principal may never be handed a forbidden atom. 409, atom names only.
     *
     * @param roleId role being written or bound
     */
    public void assertAgentBindable(UUID roleId) {
        assertAgentBindable(permissions.findByIdRoleId(roleId));
    }

    /**
     * Hard gate: every atom of {@code roleId} must fit the principal's cap in {@code workspaceId}.
     * 409, atom names only. Instance-scope bindings have no workspace cap and pass by construction
     * (same rule as the binding path).
     *
     * @param principalId agent principal
     * @param roleId      role
     * @param workspaceId workspace the cap is resolved for; {@code null} = instance binding
     */
    public void assertWithinCap(UUID principalId, UUID roleId, UUID workspaceId) {
        if (workspaceId == null) {
            return;
        }
        Set<String> exceeding = exceeding(permissions.findByIdRoleId(roleId),
                caps.resolveCapFor(principalId, workspaceId));
        if (!exceeding.isEmpty()) {
            logger.warn("[POLICY] event=workspace_role_atom_cap_rejected principal={} role={} atoms={}",
                    principalId, roleId, exceeding);
            throw new CpApiException(HttpStatus.CONFLICT, "ROLE_BINDING_EXCEEDS_CAP",
                    "role atoms exceed the agent's workspace cap: " + String.join(",", exceeding));
        }
    }

    /**
     * Compares the full `(action, resource)` pair, not only the action name. A cap of `read@*`
     * covers `read@fs:<workspace>/src`; the reverse does not. Credential resources use the same
     * coverage rule (`credential:*` covers an exact id, exact covers only itself).
     */
    private static Set<String> exceeding(Collection<GrantPresetAtom> prospective, JsonNode cap) {
        List<CapAtom> ceilings = new ArrayList<>();
        if (cap != null && cap.isArray()) {
            for (JsonNode atom : cap) {
                if (atom == null || !atom.isObject()) {
                    continue;
                }
                String action = canonicalAction(atom.path("actionClass").asText(null));
                if (action == null) {
                    continue;
                }
                String resource = atom.hasNonNull("resource")
                        ? atom.path("resource").asText()
                        : PermissionAtomCatalog.WILDCARD;
                ceilings.add(new CapAtom(action, resource));
            }
        }
        Set<String> exceeding = new LinkedHashSet<>();
        if (prospective == null || prospective.isEmpty()) {
            return exceeding;
        }
        for (GrantPresetAtom row : prospective) {
            if (row == null) {
                continue;
            }
            String action = canonicalAction(row.actionClass());
            if (action == null) {
                continue;
            }
            String resource = row.resourcePattern() == null || row.resourcePattern().isBlank()
                    ? PermissionAtomCatalog.WILDCARD
                    : row.resourcePattern();
            boolean covered = ceilings.stream().anyMatch(ceiling ->
                    ceiling.actionClass().equals(action)
                            && ToolFaceRegistry.resourceCovers(action, ceiling.resource(), resource));
            if (!covered) {
                exceeding.add(action + "@" + resource);
            }
        }
        return exceeding;
    }

    private static String canonicalAction(String actionClass) {
        if (actionClass == null || actionClass.isBlank()) {
            return null;
        }
        String value = actionClass.trim();
        String bare = AtomNames.bare(value);
        if (bare == null || bare.isBlank()) {
            return null;
        }
        return PermissionAtomCatalog.capabilityAtoms().contains(AtomNames.capability(bare))
                ? AtomNames.capability(bare)
                : AtomNames.action(bare);
    }

    private record CapAtom(String actionClass, String resource) {
    }

    /**
     * Subset gate for a role definition change: {@code added} atoms must be held by the caller
     * <b>in every scope the role is already bound in</b>, otherwise the update would materialise
     * them into a workspace (or the instance) the author cannot reach.
     *
     * <p>Only {@code added} is checked, so a reduce-right or a display-only edit never trips this
     * gate. Capability atoms are covered by {@link GrantabilityGuard}'s own capability branch, which
     * resolves them against the caller's capability projection for that exact scope.</p>
     *
     * @param added  atoms the update would newly grant (empty = nothing to check)
     * @param scopes every distinct binding scope of the role; empty = the role is unbound, so the
     *               definition-level (any-scope) judgement already applied by the caller
     */
    public void assertAddedAtomsGrantableInEveryBindingScope(Set<String> added,
                                                             Collection<AccessScope> scopes) {
        if (added == null || added.isEmpty() || scopes == null || scopes.isEmpty()) {
            return;
        }
        for (AccessScope scope : scopes) {
            grantability.assertGrantable(added, scope);
        }
    }

    /**
     * Subset gate over the exact rows an update would write.
     *
     * <p>Capability atoms must be split out before rows are built: {@link
     * GrantIntersectionEvaluator.PermissionAtom} rejects them ({@code Unknown actionClass:
     * workspace:admin}) and they carry no resource to compare anyway. They go to the guard's
     * capability branch, which answers from the caller's capability projection <b>at the same
     * scope</b> — that is the branch the counter-example needs (an author holding
     * {@code workspace:admin} in one workspace must not add it to an instance-bound role).</p>
     */
    public void assertAddedRowsGrantableInEveryBindingScope(
            Collection<GrantPresetAtom> added, Collection<AccessScope> scopes) {
        if (added == null || added.isEmpty()) {
            return;
        }
        Set<String> capabilityNames = new LinkedHashSet<>();
        Set<GrantIntersectionEvaluator.PermissionAtom> rows = new LinkedHashSet<>();
        for (GrantPresetAtom row : added) {
            if (PermissionAtomCatalog.isCapabilityAtom(row.actionClass())) {
                capabilityNames.add(row.actionClass());
            } else {
                rows.add(new GrantIntersectionEvaluator.PermissionAtom(
                        row.actionClass(), row.resourcePattern()));
            }
        }
        if (scopes == null || scopes.isEmpty()) {
            // Definition level (role currently unbound): judged "held anywhere", resource-aware.
            if (!rows.isEmpty()) {
                grantability.assertGrantableRows(rows, null);
            }
            if (!capabilityNames.isEmpty()) {
                grantability.assertGrantable(capabilityNames, null);
            }
            return;
        }
        for (AccessScope scope : scopes) {
            if (!rows.isEmpty()) {
                grantability.assertGrantableRows(rows, scope);
            }
            if (!capabilityNames.isEmpty()) {
                grantability.assertGrantable(capabilityNames, scope);
            }
        }
    }
}
