package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.entity.GrantPresetBinding;
import com.cc01cc.p.xihe.cp.policy.repository.GrantPresetBindingRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class GrantabilityGuard {
    private static final Logger logger = LoggerFactory.getLogger(GrantabilityGuard.class);
    private final RequesterAuthority requester;
    private final AuthzContext authzContext;
    private final GrantPresetBindingRepository bindings;
    private final AuditLogger audit;
    private final TransactionTemplate denialAuditTransaction;
    public GrantabilityGuard(RequesterAuthority requester,
                             AuthzContext authzContext,
                             GrantPresetBindingRepository bindings,
                             AuditLogger audit,
                             PlatformTransactionManager transactionManager) {
        this.requester = requester;
        this.authzContext = authzContext;
        this.bindings = bindings;
        this.audit = audit;
        this.denialAuditTransaction = new TransactionTemplate(transactionManager);
        this.denialAuditTransaction.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    public void assertGrantable(Set<String> atoms, AccessScope scope) {
        Set<String> requestedNames = atoms == null ? Set.of() : new LinkedHashSet<>(atoms);
        if (requestedNames.stream().anyMatch(PermissionAtomCatalog::isCapabilityAtom)) {
            UUID subjectId = requester.currentSubjectId();
            if (subjectId == null) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Authentication required");
            }
            List<String> exceeding = scope == null
                    ? exceedingInAnyScope(subjectId, requestedNames)
                    : exceedingInScope(subjectId, requestedNames, scope);
            if (requester.holdsActionAtom(subjectId, ToolFaceRegistry.ACTION_GRANT_ANY_ATOM, null)) {
                auditBypass(subjectId, requestedNames, exceeding, scope);
                return;
            }
            if (!exceeding.isEmpty()) {
                auditDenied(subjectId, requestedNames, exceeding, scope);
                throw new CpApiException(HttpStatus.FORBIDDEN, "PRIVILEGE_ESCALATION",
                        "Cannot grant atoms the caller does not hold: " + String.join(",", exceeding));
            }
            auditAllowed(subjectId, requestedNames, scope);
            return;
        }
        assertGrantableRows(atoms == null ? Set.of() : atoms.stream()
                .map(name -> new GrantIntersectionEvaluator.PermissionAtom(name,
                        canonicalResourceOf(name)))
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new)), scope);
    }
    private static String canonicalResourceOf(String name) {
        try {
            return PermissionAtomCatalog.atom(name).canonicalResource();
        } catch (RuntimeException unknownAtom) {
            return "*";
        }
    }
    public void assertGrantableRows(Set<GrantIntersectionEvaluator.PermissionAtom> requestedRows,
                                   AccessScope scope) {
        UUID subjectId = requester.currentSubjectId();
        if (subjectId == null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Authentication required");
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> requested = requestedRows == null
                ? Set.of() : new LinkedHashSet<>(requestedRows);
        if (requester.holdsActionAtom(subjectId, ToolFaceRegistry.ACTION_GRANT_ANY_ATOM, null)) {
            List<String> skipped = exceedingRows(subjectId, requested, scope);
            auditBypass(subjectId, atomRows(requested), skipped, scope);
            return;
        }
        List<String> exceeding = exceedingRows(subjectId, requested, scope);
        if (!exceeding.isEmpty()) {
            auditDenied(subjectId, atomRows(requested), exceeding, scope);
            throw new CpApiException(HttpStatus.FORBIDDEN, "PRIVILEGE_ESCALATION",
                    "Cannot grant atoms the caller does not hold: " + String.join(",", exceeding));
        }
        auditAllowed(subjectId, atomRows(requested), scope);
    }
    public void assertAgentTemplateGrantable(Set<String> atoms, AccessScope scope) {
        Set<String> requested = atoms == null ? Set.of() : new LinkedHashSet<>(atoms);
        UUID subjectId = requester.currentSubjectId();
        if (subjectId == null) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Authentication required");
        }
        String forbidden = PermissionAtomCatalog.firstForbiddenAgentPrincipalAtom(requested);
        if (forbidden != null) {
            auditDenied(subjectId, requested, List.of(forbidden), scope);
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_PRINCIPAL_FORBIDDEN_ATOMS",
                    "atoms an agent principal may never hold: " + forbidden);
        }
        if (requester.holdsActionAtom(subjectId, ToolFaceRegistry.ACTION_GRANT_ANY_ATOM, null)) {
            auditBypass(subjectId, requested, subsetMissing(subjectId, requested, scope), scope);
            return;
        }
        if (!holdsAgentTierAuthority(subjectId, scope)) {
            List<String> missing = subsetMissing(subjectId, requested, scope);
            auditDenied(subjectId, requested, missing, scope);
            throw new CpApiException(HttpStatus.FORBIDDEN, "PRIVILEGE_ESCALATION",
                    "Cannot grant atoms the caller does not hold: " + String.join(",", missing)
                            + " (agent template materialization requires CREATE_OWN_AGENT,"
                            + " MANAGE_AGENT_PRINCIPALS or MANAGE_WORKSPACE_AGENTS in this scope)");
        }
        auditAllowed(subjectId, requested, scope);
    }
    private List<String> subsetMissing(UUID subjectId, Set<String> requested, AccessScope scope) {
        return scope == null
                ? exceedingInAnyScope(subjectId, requested)
                : exceedingInScope(subjectId, requested, scope);
    }
    private boolean holdsAgentTierAuthority(UUID subjectId, AccessScope scope) {
        if (requester.holdsActionAtom(subjectId, ToolFaceRegistry.ACTION_MANAGE_AGENT_PRINCIPALS, null)) {
            return true;
        }
        if (scope == null || scope.isInstance()) {
            return requester.holdsActionAtom(subjectId, ToolFaceRegistry.ACTION_CREATE_OWN_AGENT, null);
        }
        return requester.holdsActionAtom(subjectId, ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS,
                scope.id());
    }
    private List<String> exceedingRows(UUID subjectId,
            Set<GrantIntersectionEvaluator.PermissionAtom> requested, AccessScope scope) {
        if (scope == null) {
            AuthzContext.Capabilities capabilities = authzContext.capabilitiesFor(subjectId);
            List<UUID> scopes = new ArrayList<>();
            scopes.add(null);
            for (GrantPresetBinding binding : bindings.findBySubjectTypeAndSubjectIdAndScopeType(
                    AuthzContext.SUBJECT_USER, subjectId, AccessScope.WORKSPACE)) {
                scopes.add(binding.getScopeId());
            }
            List<String> denied = new ArrayList<>();
            for (GrantIntersectionEvaluator.PermissionAtom atom : requested) {
                boolean allowed = scopes.stream().anyMatch(workspaceId -> heldCovers(
                        requester.actionPermissions(subjectId, workspaceId), capabilities,
                        workspaceId, atom));
                if (!allowed) {
                    denied.add(atom.actionClass() + "@" + atom.resource());
                }
            }
            return denied;
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> held = requester.actionPermissions(subjectId, scope.id());
        AuthzContext.Capabilities capabilities = authzContext.capabilitiesFor(subjectId);
        List<String> denied = new ArrayList<>();
        for (GrantIntersectionEvaluator.PermissionAtom atom : requested) {
            if (!heldCovers(held, capabilities, scope.id(), atom)) {
                denied.add(atom.actionClass() + "@" + atom.resource());
            }
        }
        return denied;
    }
    private boolean heldCovers(Set<GrantIntersectionEvaluator.PermissionAtom> held,
            AuthzContext.Capabilities capabilities, UUID workspaceId,
            GrantIntersectionEvaluator.PermissionAtom atom) {
        if (PermissionAtomCatalog.isCapabilityAtom(atom.actionClass())) {
            return capabilityHeld(capabilities, atom.actionClass(), workspaceId);
        }
        if ("*".equals(atom.resource())) {
            return held.contains(atom);
        }
        return held.stream().anyMatch(grant -> grant.actionClass().equals(atom.actionClass())
                && !ResourceNamespaces.mcpChannelRequiresExplicitGrant(
                        grant.resource(), atom.resource())
                && (grant.resource().equals(atom.resource())
                || LayeredPolicyResolver.matches(grant.resource(), atom.resource(), ToolShape.OPAQUE)));
    }
    private static Set<String> atomNames(Set<GrantIntersectionEvaluator.PermissionAtom> atoms) {
        return atoms.stream().map(GrantIntersectionEvaluator.PermissionAtom::actionClass)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    }
    private static Set<String> atomRows(Set<GrantIntersectionEvaluator.PermissionAtom> atoms) {
        return atoms.stream().map(atom -> atom.actionClass() + "@" + atom.resource())
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    }
    private List<String> exceedingInScope(UUID subjectId, Set<String> requested, AccessScope scope) {
        Set<String> held = requester.actionAtoms(subjectId, scope.id());
        AuthzContext.Capabilities capabilities = authzContext.capabilitiesFor(subjectId);
        List<String> exceeding = new ArrayList<>();
        for (String atom : requested) {
            boolean allowed = PermissionAtomCatalog.isCapabilityAtom(atom)
                    ? capabilityHeld(capabilities, atom, scope.id())
                    : held.contains(atom);
            if (!allowed) {
                exceeding.add(atom);
            }
        }
        return exceeding;
    }
    private List<String> exceedingInAnyScope(UUID subjectId, Set<String> requested) {
        Set<String> held = new LinkedHashSet<>(requester.actionAtoms(subjectId, null));
        List<UUID> workspaceIds = new ArrayList<>();
        for (GrantPresetBinding binding : bindings.findBySubjectTypeAndSubjectIdAndScopeType(
                AuthzContext.SUBJECT_USER, subjectId, AccessScope.WORKSPACE)) {
            workspaceIds.add(binding.getScopeId());
            held.addAll(requester.actionAtoms(subjectId, binding.getScopeId()));
        }
        AuthzContext.Capabilities capabilities = authzContext.capabilitiesFor(subjectId);
        List<String> exceeding = new ArrayList<>();
        for (String atom : requested) {
            boolean allowed;
            if (PermissionAtomCatalog.isCapabilityAtom(atom)) {
                allowed = capabilityHeld(capabilities, atom, null)
                        || workspaceIds.stream().anyMatch(workspaceId ->
                        capabilityHeld(capabilities, atom, workspaceId));
            } else {
                allowed = held.contains(atom);
            }
            if (!allowed) {
                exceeding.add(atom);
            }
        }
        return exceeding;
    }
    private static boolean capabilityHeld(AuthzContext.Capabilities capabilities, String atom,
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
    private void auditAllowed(UUID subjectId, Set<String> atoms, AccessScope scope) {
        audit.recordDurableChange(subjectId.toString(), scopeId(scope), "role_grant_guard_allowed",
                "role_grant", auditResourceId(scope), detail(atoms, scope, false));
    }
    private void auditBypass(UUID subjectId, Set<String> requested, List<String> skipped,
                             AccessScope scope) {
        logger.warn("[POLICY] event=role_grant_guard_bypassed actor={} scope={} atoms={} skipped={}",
                subjectId, scopeKey(scope), requested, skipped);
        audit.recordDurableChange(subjectId.toString(), scopeId(scope), "role_grant_guard_bypassed",
                "role_grant", auditResourceId(scope),
                detail(requested, scope, true) + " skipped=" + skipped);
    }
    private void auditDenied(UUID subjectId, Set<String> requested, List<String> exceeding,
                             AccessScope scope) {
        logger.warn("[POLICY] event=role_grant_guard_denied actor={} scope={} atoms={} exceeding={}",
                subjectId, scopeKey(scope), requested, exceeding);
        try {
            denialAuditTransaction.executeWithoutResult(status ->
                    audit.recordDurableChange(subjectId.toString(), scopeId(scope),
                            "role_grant_guard_denied", "role_grant", auditResourceId(scope),
                            detail(requested, scope, false) + " exceeding=" + exceeding));
        } catch (RuntimeException auditFailure) {
            logger.error("[POLICY] event=role_grant_guard_audit_failed actor={} scope={}",
                    subjectId, scopeKey(scope), auditFailure);
        }
    }
    private static String detail(Set<String> atoms, AccessScope scope, boolean bypass) {
        return "scope=" + scopeKey(scope) + " atoms=" + String.join(",", atoms)
                + " bypass=" + bypass;
    }
    private static String scopeKey(AccessScope scope) {
        return scope == null ? "definition" : scope.toString();
    }
    private static String auditResourceId(AccessScope scope) {
        if (scope == null) {
            return "definition";
        }
        return scope.isInstance() ? "instance" : scope.id().toString();
    }
    private static String scopeId(AccessScope scope) {
        return scope == null || scope.isInstance() ? null : scope.id().toString();
    }
}
