package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.policy.repository.AuthorizationGrantRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Component
public class RequesterAuthority {
    private static final Logger logger = LoggerFactory.getLogger(RequesterAuthority.class);
    private final AuthorizationGrantRepository grantRepository;
    private final GrantIntersectionEvaluator evaluator;
    private final AuthzContext authzContext;
    private final OrgUnitGrants orgUnitGrants;
    private final AgentPrincipalRepository agentPrincipals;
    @Autowired
    public RequesterAuthority(AuthorizationGrantRepository grantRepository,
                              GrantIntersectionEvaluator evaluator,
                              AuthzContext authzContext,
                              OrgUnitGrants orgUnitGrants,
                              AgentPrincipalRepository agentPrincipals) {
        this.grantRepository = grantRepository;
        this.evaluator = evaluator;
        this.authzContext = authzContext;
        this.orgUnitGrants = orgUnitGrants;
        this.agentPrincipals = agentPrincipals;
    }
    public RequesterAuthority(AuthorizationGrantRepository grantRepository,
                              GrantIntersectionEvaluator evaluator,
                              AuthzContext authzContext,
                              OrgUnitGrants orgUnitGrants) {
        this(grantRepository, evaluator, authzContext, orgUnitGrants, null);
    }
     private List<AuthorizationGrant> withOrgUnitGrants(String principalType, UUID subjectId,
                                                       List<AuthorizationGrant> scopedGrants) {
        return OrgUnitGrants.merge(scopedGrants, orgUnitGrants.forPrincipal(principalType, subjectId));
    }
    public UUID currentSubjectId() {
        return parse(TenantContext.getUserId());
    }
    public boolean holdsActionAtom(String actionClass) {
        UUID subjectId = currentSubjectId();
        return subjectId != null && holdsActionAtom(subjectId, actionClass, null);
    }
    public boolean holdsCapabilityAtom(String atom) {
        UUID subjectId = currentSubjectId();
        return subjectId != null && authzContext.capabilitiesFor(subjectId)
                .holdsCapability(AtomNames.capability(atom), null);
    }
    public boolean requireActionAtom(String actionClass) {
        if (holdsActionAtom(actionClass)) {
            return true;
        }
        throw actionAtomDenied(actionClass);
    }
    public boolean requireCapabilityAtom(String atom) {
        if (holdsCapabilityAtom(atom)) {
            return true;
        }
        String canonical = AtomNames.capability(atom);
        Map<String, Object> miss = missingAtom(-1, null, canonical, "*", "capability_not_held");
        throw denial(canonical, miss, -1);
    }
    private CpApiException actionAtomDenied(String actionClass) {
        String canonical = AtomNames.action(actionClass);
        if (ToolFaceRegistry.isCredentialActionClass(canonical)) {
            return denial(canonical, missingAtom(-1, null, canonical, null,
                    "credential_use_requires_concrete_resource"), -1);
        }
        String resource = ResourceNamespaces.canonicalResourceFor(canonical);
        try {
            UUID workspaceId = parse(TenantContext.getWorkspaceId());
            PolicyRequest request = new PolicyRequest("authorization.deny", List.of(canonical),
                    List.of(resource), ToolShape.OPAQUE, TenantContext.getUserId(),
                    TenantContext.getWorkspaceId(), null, null, null);
            GrantIntersectionEvaluator.GrantExplanation explanation =
                    explainForUser(request, workspaceId);
            if (explanation.allowed()) {
                return denial(canonical, missingAtom(-1, null, canonical, resource,
                        "denied_by_gate_outside_grant_atoms"), -1);
            }
            GrantIntersectionEvaluator.MissingLevel miss = explanation.missingAtom();
            Map<String, Object> row = miss == null
                    ? missingAtom(-1, null, canonical, resource, "not_evaluated")
                    : missingAtom(miss.level(), miss.levelLabel(), miss.actionClass(),
                            miss.resource(), miss.reason());
            return denial(canonical, row, explanation.deepestMissingLevel());
        } catch (RuntimeException unavailable) {
            logger.warn("[AUTH] action_atom_deny_explanation_unavailable atom={} reason={}",
                    canonical, unavailable.getClass().getSimpleName());
            return denial(canonical, missingAtom(-1, null, canonical, resource,
                    "explanation_unavailable"), -1);
        }
    }
    private static CpApiException denial(String atom, Map<String, Object> missingAtom, int missingLevel) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("missingAtom", missingAtom);
        extra.put("missingLevel", missingLevel);
        return new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                "Access denied: missing " + atom).withExtra(extra);
    }
    private static Map<String, Object> missingAtom(int level, String levelLabel, String actionClass,
                                                   String resource, String reason) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("level", level);
        row.put("levelLabel", levelLabel);
        row.put("actionClass", actionClass);
        row.put("resource", resource);
        row.put("reason", reason);
        return row;
    }
    public boolean holdsActionAtom(UUID subjectId, String actionClass, UUID workspaceId) {
        if (subjectId == null || actionClass == null) {
            return false;
        }
        return actionAtoms(subjectId, workspaceId).contains(AtomNames.action(actionClass));
    }
    public boolean holdsActionAtom(String subjectId, String actionClass, String resource,
                                   UUID workspaceId) {
        UUID subject = parse(subjectId);
        if (subject == null) {
            return false;
        }
        return holdsActionAtom(subject, actionClass, resource, workspaceId);
    }
    public boolean holdsActionAtom(UUID subjectId, String actionClass, String resource,
                                   UUID workspaceId) {
        if (subjectId == null || actionClass == null || resource == null) {
            return false;
        }
        String canonical = AtomNames.action(actionClass);
        for (GrantIntersectionEvaluator.PermissionAtom atom :
                actionPermissions(subjectId, workspaceId)) {
            if (atom.actionClass().equals(canonical)
                    && evaluator.matchesResource(atom.resource(), resource, ToolShape.OPAQUE)) {
                return true;
            }
        }
        return false;
    }
    public boolean isAgentOwner(UUID subjectId, UUID agentOwnerUserId) {
        return subjectId != null && agentOwnerUserId != null && agentOwnerUserId.equals(subjectId);
    }
    public boolean allowsForUser(PolicyRequest request, UUID scopeWorkspaceId) {
        return explainForUser(request, scopeWorkspaceId).allowed();
    }
    public GrantIntersectionEvaluator.GrantExplanation explainForUser(PolicyRequest request,
                                                                     UUID scopeWorkspaceId) {
        if (request == null || request.userId() == null) {
            return GrantIntersectionEvaluator.GrantExplanation.deniedBeforeEvaluation(
                    GrantIntersectionEvaluator.REASON_NO_SUBJECT);
        }
        UUID subjectId = UUID.fromString(request.userId());
        List<GrantIntersectionEvaluator.GrantAtom> atoms = evaluator.unionAttributed(
                withOrgUnitGrants(GrantPrincipalPathResolver.USER, subjectId,
                        grantRepository.findScopedGrants(GrantPrincipalPathResolver.USER, subjectId,
                                GrantSources.EVALUATION_SOURCES, scopeWorkspaceId)));
        return evaluator.explain(request, List.of(
                new GrantIntersectionEvaluator.PrincipalLevel("user-grants", atoms)));
    }
    public Set<String> actionAtoms(UUID subjectId, UUID workspaceId) {
        if (subjectId == null) {
            return Set.of();
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> atoms;
        try {
            atoms = effectiveActionPermissions(subjectId, workspaceId);
        } catch (RuntimeException e) {
            throw evaluationUnavailable("action_atom_evaluation_failed", subjectId, workspaceId, e);
        }
        Set<String> names = new LinkedHashSet<>();
        atoms.forEach(atom -> names.add(atom.actionClass()));
        return Set.copyOf(names);
    }
    public Set<GrantIntersectionEvaluator.PermissionAtom> agentOwnershipPermissions(UUID subjectId) {
        if (subjectId == null || agentPrincipals == null) {
            return Set.of();
        }
        List<AgentPrincipal> owned = agentPrincipals.findByAgentOwnerUserId(subjectId);
        if (owned.isEmpty()) {
            return Set.of();
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> rows = new LinkedHashSet<>();
        for (AgentPrincipal principal : owned) {
            String resource = ResourceNamespaces.agentResource(principal.getId());
            rows.add(new GrantIntersectionEvaluator.PermissionAtom(
                    ToolFaceRegistry.ACTION_AGENT_OWNER_READ, resource));
            rows.add(new GrantIntersectionEvaluator.PermissionAtom(
                    ToolFaceRegistry.ACTION_AGENT_OWNER_CONFIGURE, resource));
            rows.add(new GrantIntersectionEvaluator.PermissionAtom(
                    ToolFaceRegistry.ACTION_AGENT_OWNER_STOP, resource));
        }
        return Set.copyOf(rows);
    }
    private Set<GrantIntersectionEvaluator.PermissionAtom> effectiveActionPermissions(
            UUID subjectId, UUID workspaceId) {
        Set<GrantIntersectionEvaluator.PermissionAtom> granted = evaluator.union(
                withOrgUnitGrants(AuthzContext.SUBJECT_USER, subjectId,
                        grantRepository.findScopedGrants(AuthzContext.SUBJECT_USER,
                                subjectId, GrantSources.EVALUATION_SOURCES, workspaceId)));
        Set<GrantIntersectionEvaluator.PermissionAtom> ownership =
                agentOwnershipPermissions(subjectId);
        if (ownership.isEmpty()) {
            return granted;
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> union = new LinkedHashSet<>(granted);
        union.addAll(ownership);
        return Set.copyOf(union);
    }
    public Set<String> atomSources(UUID subjectId, String actionClass, UUID workspaceId) {
        return atomSourceLookup(subjectId, actionClass, workspaceId).sources();
    }
    public AtomSourceLookup atomSourceLookup(UUID subjectId, String actionClass, UUID workspaceId) {
        if (subjectId == null || actionClass == null) {
            return AtomSourceLookup.none();
        }
        LinkedHashSet<String> sources = new LinkedHashSet<>();
        try {
            String wanted = AtomNames.action(actionClass);
            for (AuthorizationGrant grant : withOrgUnitGrants(AuthzContext.SUBJECT_USER, subjectId,
                    grantRepository.findScopedGrants(AuthzContext.SUBJECT_USER,
                            subjectId, GrantSources.EVALUATION_SOURCES, workspaceId))) {
                if (grant.getPermissions() == null) {
                    continue;
                }
                for (tools.jackson.databind.JsonNode permission : grant.getPermissions()) {
                    String stored = permission.path("actionClass").asText();
                    if (wanted.equals(AtomNames.action(AtomNames.bare(stored)))) {
                        sources.add(grant.getSource());
                        break;
                    }
                }
            }
        } catch (RuntimeException e) {
            logger.warn("[POLICY] event=workspace_atom_source_lookup_failed subject={} atom={} failureType={} status=unavailable",
                    subjectId, actionClass, e.getClass().getSimpleName());
            return AtomSourceLookup.unavailable(e.getClass().getSimpleName());
        }
        return sources.isEmpty() ? AtomSourceLookup.none() : AtomSourceLookup.present(Set.copyOf(sources));
    }
    public void logActionAtomDenied(String atom, UUID subjectId, UUID workspaceId) {
        String catalogAtom = PermissionAtomCatalog.isActionAtom(atom)
                || PermissionAtomCatalog.isCapabilityAtom(atom)
                ? (PermissionAtomCatalog.isCapabilityAtom(atom)
                        ? AtomNames.capability(atom) : AtomNames.action(atom))
                : "-";
        AtomSourceLookup lookup = atomSourceLookup(subjectId, catalogAtom, workspaceId);
        String joined = lookup.sources().stream().sorted()
                .collect(java.util.stream.Collectors.joining(","));
        logger.warn("[POLICY] event=action_atom_denied atom={} subject={} workspaceId={} source={}",
                catalogAtom, subjectId == null ? "-" : subjectId,
                workspaceId == null ? "-" : workspaceId,
                lookup.sourceField(joined));
    }
    public Set<GrantIntersectionEvaluator.PermissionAtom> actionPermissions(UUID subjectId,
                                                                            UUID workspaceId) {
        if (subjectId == null) {
            return Set.of();
        }
        try {
            return effectiveActionPermissions(subjectId, workspaceId);
        } catch (RuntimeException e) {
            throw evaluationUnavailable("tool_permission_evaluation_failed", subjectId, workspaceId, e);
        }
    }
    public void requireManageRoles() {
        if (!holdsActionAtom(ToolFaceRegistry.ACTION_MANAGE_ROLES)) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "MANAGE_ROLES is required to administer access roles");
        }
    }
    public void requireWorkspaceBindingAuthority(UUID workspaceId) {
        UUID subjectId = currentSubjectId();
        if (subjectId == null
                || !holdsActionAtom(subjectId, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
                workspaceId)) {
            logger.warn("[POLICY] event=binding_write_denied workspaceId={} reason=no_manage_workspace_agents",
                    workspaceId);
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "MANAGE_WORKSPACE_AGENTS is required to administer this workspace's bindings");
        }
    }
    public void requireMayGrant(Set<String> requestedAtoms, UUID workspaceId) {
        UUID subjectId = currentSubjectId();
        if (subjectId == null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Authentication required");
        }
        Set<String> held = actionAtoms(subjectId, workspaceId);
        AuthzContext.Capabilities capabilities = authzContext.capabilitiesFor(subjectId);
        for (String atom : requestedAtoms) {
            boolean allowed = PermissionAtomCatalog.isCapabilityAtom(atom)
                    ? mayGrantCapability(capabilities, atom, workspaceId)
                    : held.contains(atom);
            if (!allowed) {
                logActionAtomDenied(atom, subjectId, workspaceId);
                throw new CpApiException(HttpStatus.FORBIDDEN, "PRIVILEGE_ESCALATION",
                        "Cannot grant an atom the caller does not hold: " + atom);
            }
        }
    }
    private static boolean mayGrantCapability(AuthzContext.Capabilities capabilities, String atom,
                                              UUID workspaceId) {
        if (capabilities.holdsCapability(atom, workspaceId)) {
            return true;
        }
        for (String holder : PermissionAtomCatalog.impliedHolders(atom)) {
            if (capabilities.holdsCapability(holder, workspaceId)) {
                return true;
            }
        }
        return false;
    }
    public boolean canManageRoles() {
        return holdsActionAtom(ToolFaceRegistry.ACTION_MANAGE_ROLES);
    }
    public static final String POLICY_EVALUATION_FAILED = "POLICY_EVALUATION_FAILED";
    private CpApiException evaluationUnavailable(String event, UUID subjectId, UUID workspaceId,
                                                 RuntimeException cause) {
        logger.error("[POLICY] event={} subject={} workspaceId={} failureType={} decision=fail-closed status=500",
                event, subjectId, workspaceId, cause.getClass().getSimpleName(), cause);
        return new CpApiException(HttpStatus.INTERNAL_SERVER_ERROR, POLICY_EVALUATION_FAILED,
                "Authorization could not be evaluated (" + cause.getClass().getSimpleName()
                        + "); the request is refused (fail-closed)", cause);
    }
    public enum AtomSourceStatus {
        PRESENT,
        NONE,
        UNAVAILABLE
    }
    public record AtomSourceLookup(Set<String> sources, AtomSourceStatus status, String failureType) {
        static AtomSourceLookup present(Set<String> sources) {
            return new AtomSourceLookup(sources, AtomSourceStatus.PRESENT, "-");
        }
        static AtomSourceLookup none() {
            return new AtomSourceLookup(Set.of(), AtomSourceStatus.NONE, "-");
        }
        static AtomSourceLookup unavailable(String failureType) {
            return new AtomSourceLookup(Set.of(), AtomSourceStatus.UNAVAILABLE, failureType);
        }
        public String sourceField(String joinedSources) {
            return switch (status) {
                case UNAVAILABLE -> "unavailable";
                case NONE -> "none";
                case PRESENT -> joinedSources;
            };
        }
    }
    private static UUID parse(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
