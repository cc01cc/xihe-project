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
    public void assertAgentBindable(Collection<GrantPresetAtom> prospective) {
        List<String> violations = agentBindingViolations(prospective);
        if (!violations.isEmpty()) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_PRINCIPAL_FORBIDDEN_ATOMS",
                    "role carries atoms an agent principal may never hold: "
                            + String.join(",", violations));
        }
    }
    public boolean canBindToAgentPrincipal(Collection<GrantPresetAtom> prospective) {
        return agentBindingViolations(prospective).isEmpty();
    }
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
    public void assertAgentBindable(UUID roleId) {
        assertAgentBindable(permissions.findByIdRoleId(roleId));
    }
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
    public void assertAddedAtomsGrantableInEveryBindingScope(Set<String> added,
                                                             Collection<AccessScope> scopes) {
        if (added == null || added.isEmpty() || scopes == null || scopes.isEmpty()) {
            return;
        }
        for (AccessScope scope : scopes) {
            grantability.assertGrantable(added, scope);
        }
    }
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
