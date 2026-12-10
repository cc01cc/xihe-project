package com.cc01cc.p.xihe.cp.principal.service;


import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPreset;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.PermissionAtomCatalog;
import com.cc01cc.p.xihe.cp.policy.GrantSources;
import com.cc01cc.p.xihe.cp.policy.HookAdvisorRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PrincipalCapSupport — split out of {@link AgentPrincipalService} (task-1266 第 1 波).
 *
 * <p>Behavior-neutral move: repositories, transaction boundaries and error codes stay owned by
 * the core service; this class reaches them through {@code s}.</p>
 */
public class PrincipalCapSupport {
    private final AgentPrincipalService s;

    public PrincipalCapSupport(AgentPrincipalService s) {
        this.s = s;
    }

    public JsonNode resolveCapFor(UUID principalId, UUID workspaceId) {
        // task-448 (C1): the cap value has a single computation point — evaluateCap. The public
        // live-cap read face (resolveCapWithSourceFor) delegates to the same evaluation, so the wire
        // cap and the internal consumers can never diverge. V16 no-cache semantics are unchanged.
        return toJson(evaluateCap(principalId, workspaceId).effective());
    }

    public JsonNode resolveCapFor(String principalIdValue, String workspaceIdValue) {
        return resolveCapFor(s.lifecycle.parseUuid(principalIdValue, "INVALID_AGENT_PRINCIPAL"),
                s.lifecycle.parseUuid(workspaceIdValue, "INVALID_WORKSPACE"));
    }

    AgentPrincipalService.CapEvaluation evaluateCap(UUID principalId, UUID workspaceId) {
        AgentPrincipalService.ActiveWorkspaceBinding binding = s.binding.requireActiveWorkspaceBinding(principalId, workspaceId);
        AgentPrincipal principal = binding.principal();
        AgentPrincipalService.AtomEvaluation principalEval = principalEffectiveAtomsWithProvenance(principal.getId(), workspaceId);
        Set<GrantIntersectionEvaluator.PermissionAtom> bindingPermissions;
        String bindingSource;
        List<UUID> bindingGrantIds;
        Map<String, String> bindingGrantSources;
        if (binding.workspaceAgent() == null) {
            // PLAN-0629: access granted by a workspace role binding, no binding row involved.
            List<AuthorizationGrant> roleGrantRows = s.grantRepository.findScopedGrants(
                    GrantPrincipalPathResolver.AGENT_PRINCIPAL, principal.getId(),
                    GrantSources.EVALUATION_SOURCES, workspaceId);
            java.util.Collection<AuthorizationGrant> expanded =
                    s.orgUnitGrants.forPrincipal(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principal.getId());
            bindingPermissions = s.evaluator.union(s.orgUnitGrants.merge(roleGrantRows, expanded));
            bindingSource = "role-binding";
            bindingGrantIds = grantIds(roleGrantRows, expanded);
            bindingGrantSources = s.grantSources(roleGrantRows, expanded);
        } else {
            bindingPermissions = parsePermissions(binding.workspaceAgent().getPermissionsSnapshot());
            bindingSource = "binding-snapshot";
            bindingGrantIds = List.of();
            bindingGrantSources = Map.of();
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> effective =
                s.retainCovered(bindingPermissions, principalEval.atoms());
        // task-87: ONE label map for the whole provenance face, keyed by grant id and covering the
        // union of both id lists (the contract shape). Merging here — not in the caller — keeps the
        // "single computation point" property: the wire can never label an id it did not return.
        Map<String, String> grantSources = new LinkedHashMap<>(principalEval.grantSources());
        grantSources.putAll(bindingGrantSources);
        return new AgentPrincipalService.CapEvaluation(effective, bindingSource, principalEval.grantIds(), bindingGrantIds,
                grantSources, binding);
    }

    static List<UUID> grantIds(List<AuthorizationGrant> rows,
                                       java.util.Collection<AuthorizationGrant> expanded) {
        List<UUID> ids = new java.util.ArrayList<>();
        for (AuthorizationGrant grant : rows) {
            if (grant.getId() != null) {
                ids.add(grant.getId());
            }
        }
        for (AuthorizationGrant grant : expanded) {
            if (grant.getId() != null) {
                ids.add(grant.getId());
            }
        }
        return ids.stream().distinct().toList();
    }

    static void putGrantSource(Map<String, String> labels, AuthorizationGrant grant) {
        if (grant.getId() == null) {
            return;
        }
        // putIfAbsent: the same row can appear in both lists (rows ∪ expansion); first label wins and
        // the key set stays exactly one label per id.
        labels.putIfAbsent(grant.getId().toString(), GrantSources.provenanceSource(grant.getSource()));
    }

    public AgentPrincipalService.DefaultModel defaultModel(UUID principalId, UUID workspaceId) {
        AgentPrincipal principal = s.binding.requireActiveWorkspaceBinding(principalId, workspaceId).principal();
        return new AgentPrincipalService.DefaultModel(principal.getDefaultModelProvider(), principal.getDefaultModelName());
    }

    public JsonNode resolveSessionCap(String principalIdValue, String workspaceIdValue) {
        return resolveCapFor(principalIdValue, workspaceIdValue);
    }

    public AgentPrincipalService.EffectiveCapResult resolveCapWithSourceFor(String actorIdValue, String principalIdValue,
                                                      String workspaceIdValue) {
        UUID actorId = s.lifecycle.parseUuid(actorIdValue, "INVALID_ACTOR");
        UUID principalId = s.lifecycle.parseUuid(principalIdValue, "INVALID_AGENT_PRINCIPAL");
        UUID workspaceId = s.lifecycle.parseUuid(workspaceIdValue, "INVALID_WORKSPACE");
        s.lifecycle.requireWorkspaceMember(actorId, workspaceId);
        AgentPrincipalService.CapEvaluation eval = evaluateCap(principalId, workspaceId);
        AgentPrincipal principal = eval.binding().principal();
        return new AgentPrincipalService.EffectiveCapResult(principalId, workspaceId, toJson(eval.effective()),
                eval.bindingSource(), eval.principalGrantIds(), eval.bindingGrantIds(),
                eval.grantSources(), eval.binding().workspaceAgent() != null,
                !AgentAvailabilityGuard.isActivelyUsable(principal));
    }

    Set<GrantIntersectionEvaluator.PermissionAtom> principalEffectiveAtoms(UUID principalId,
                                                                                  UUID workspaceId) {
        // task-448 (C1): thin delegate — the computation (and its grant provenance) lives in one place.
        return principalEffectiveAtomsWithProvenance(principalId, workspaceId).atoms();
    }

    public AgentPrincipalService.AtomEvaluation principalEffectiveAtomsWithProvenance(UUID principalId, UUID workspaceId) {
        List<AuthorizationGrant> roleRows = s.grantRepository.findScopedGrants(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                List.of(GrantSources.ASSIGNED, GrantSources.CREDENTIAL_BINDING), workspaceId);
        java.util.Collection<AuthorizationGrant> expanded =
                s.orgUnitGrants.forPrincipal(GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId);
        AgentPrincipal principal = s.agentPrincipalRepository.findById(principalId).orElse(null);
        boolean templateGrantsEnabled = templateGrantsEnabled(principal);
        if (!roleRows.isEmpty()) {
            // task-2075: this is the one explicit exception to the task-946 narrow branch. A
            // SYSTEM_PRESET guard whose own hooks declaration is enabled consumes its template
            // default_grants alongside its role rows. Ordinary agents never enter this branch.
            List<AuthorizationGrant> evaluatedRows = roleRows;
            if (templateGrantsEnabled) {
                List<AuthorizationGrant> templateRows = s.grantRepository.findScopedGrants(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                        List.of(GrantSources.TEMPLATE), workspaceId);
                if (!templateRows.isEmpty()) {
                    evaluatedRows = new java.util.ArrayList<>(roleRows);
                    evaluatedRows.addAll(templateRows);
                }
            }
            return new AgentPrincipalService.AtomEvaluation(
                    s.evaluator.union(s.orgUnitGrants.merge(evaluatedRows, expanded)),
                    grantIds(evaluatedRows, expanded), s.grantSources(evaluatedRows, expanded));
        }
        List<String> fallbackSources = templateGrantsEnabled || !isSystemPreset(principal)
                ? GrantSources.EVALUATION_SOURCES
                : GrantSources.EVALUATION_SOURCES.stream()
                        .filter(source -> !GrantSources.TEMPLATE.equals(source))
                        .toList();
        List<AuthorizationGrant> evaluationRows = s.grantRepository.findScopedGrants(
                GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                fallbackSources, workspaceId);
        return new AgentPrincipalService.AtomEvaluation(s.evaluator.union(s.orgUnitGrants.merge(evaluationRows, expanded)),
                grantIds(evaluationRows, expanded), s.grantSources(evaluationRows, expanded));
    }

    private static boolean templateGrantsEnabled(AgentPrincipal principal) {
        return isSystemPreset(principal) && HookAdvisorRegistry.hasEnabledGuard(principal.getHooks());
    }

    private static boolean isSystemPreset(AgentPrincipal principal) {
        return principal != null && AgentPrincipal.ORIGIN_SYSTEM_PRESET.equals(principal.getOrigin());
    }

    Set<GrantIntersectionEvaluator.PermissionAtom> roleBaselineAtoms(UUID principalId,
                                                                            UUID workspaceId) {
        Set<GrantIntersectionEvaluator.PermissionAtom> baseline = new LinkedHashSet<>(
                s.evaluator.union(s.grantRepository.findScopedGrants(
                        GrantPrincipalPathResolver.AGENT_PRINCIPAL, principalId,
                        List.of(GrantSources.ASSIGNED, GrantSources.CREDENTIAL_BINDING), workspaceId)));
        if (workspaceRoleIds(principalId, workspaceId).isEmpty()) {
            GrantPreset defaultRole = s.binding.requireRole(AgentPrincipalService.DEFAULT_AGENT_WORKSPACE_ROLE);
            for (String name : s.binding.roleAtomNames(defaultRole.getId())) {
                if (!PermissionAtomCatalog.isActionAtom(name)
                        || PermissionAtomCatalog.firstForbiddenAgentPrincipalAtom(List.of(name)) != null) {
                    continue;
                }
                baseline.add(new GrantIntersectionEvaluator.PermissionAtom(name,
                        PermissionAtomCatalog.atom(name).canonicalResource()));
            }
        }
        return Set.copyOf(baseline);
    }

    List<UUID> workspaceRoleIds(UUID principalId, UUID workspaceId) {
        return s.roleBindingRepository
                .findBySubjectTypeAndScopeTypeAndScopeId(GrantPrincipalPathResolver.AGENT_PRINCIPAL,
                        "workspace", workspaceId)
                .stream()
                .filter(row -> principalId.equals(row.getSubjectId()))
                .map(GrantPresetBinding::getRoleId)
                .toList();
    }

    public Set<GrantIntersectionEvaluator.PermissionAtom> parsePermissions(JsonNode permissions) {
        try {
            return s.evaluator.parse(permissions);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_PERMISSION_ATOMS",
                    "Permission atoms are invalid", e);
        }
    }

    boolean isSubset(Set<GrantIntersectionEvaluator.PermissionAtom> candidate,
                             Set<GrantIntersectionEvaluator.PermissionAtom> ceiling) {
        return candidate.stream().allMatch(atom -> isCoveredBy(atom, ceiling));
    }

    List<String> exceeding(Set<GrantIntersectionEvaluator.PermissionAtom> cap,
                                   Set<GrantIntersectionEvaluator.PermissionAtom> ceiling) {
        return cap.stream().filter(atom -> !isCoveredBy(atom, ceiling))
                .map(atom -> atom.actionClass() + "@" + atom.resource())
                .distinct().sorted().toList();
    }

    public boolean isCoveredBy(GrantIntersectionEvaluator.PermissionAtom candidate,
                                Set<GrantIntersectionEvaluator.PermissionAtom> ceiling) {
        return ceiling.stream().anyMatch(atom -> atom.actionClass().equals(candidate.actionClass())
                && ToolFaceRegistry.resourceCovers(candidate.actionClass(), atom.resource(),
                        candidate.resource()));
    }

    List<String> uncoveredCredentialAtoms(
            Set<GrantIntersectionEvaluator.PermissionAtom> candidate,
            Set<GrantIntersectionEvaluator.PermissionAtom> ceiling) {
        return candidate.stream()
                .filter(atom -> ToolFaceRegistry.isCredentialActionClass(atom.actionClass()))
                .filter(atom -> !isCoveredBy(atom, ceiling))
                .map(GrantIntersectionEvaluator.PermissionAtom::resource)
                .distinct()
                .sorted()
                .toList();
    }

    public ArrayNode toJson(Set<GrantIntersectionEvaluator.PermissionAtom> permissions) {
        ArrayNode result = s.objectMapper.createArrayNode();
        permissions.stream()
                .sorted(Comparator.comparing(GrantIntersectionEvaluator.PermissionAtom::actionClass)
                        .thenComparing(GrantIntersectionEvaluator.PermissionAtom::resource))
                .forEach(permission -> {
                    ObjectNode atom = s.objectMapper.createObjectNode();
                    atom.put("actionClass", permission.actionClass());
                    if (!"*".equals(permission.resource())) {
                        atom.put("resource", permission.resource());
                    }
                    result.add(atom);
                });
        return result;
    }
}
