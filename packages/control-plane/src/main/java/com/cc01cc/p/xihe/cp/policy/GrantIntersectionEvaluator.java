package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.policy.entity.AuthorizationGrant;
import com.cc01cc.p.xihe.cp.policy.condition.ConditionBaseline;
import com.cc01cc.p.xihe.cp.policy.condition.ConditionGate;
import tools.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Component
public class GrantIntersectionEvaluator {
    private static final Set<String> ACTION_CLASSES = ToolFaceRegistry.builtinActionClasses();
    private static final String APPROVE_ACTION = AtomNames.action(ToolFaceRegistry.ACTION_APPROVE);
    public static final String REASON_EMPTY_REQUEST = "empty-request";
    public static final String REASON_EMPTY_PRINCIPAL_PATH = "empty-principal-path";
    public static final String REASON_NO_SUBJECT = "no-subject";
    public static final String REASON_UNKNOWN_ACTION_CLASS = "unknown-action-class";
    public static final String REASON_BLANK_RESOURCE = "blank-resource";
    public static final String REASON_LEVEL_WITHOUT_GRANTS = "level-without-grants";
    public static final String REASON_NO_MATCHING_ATOM = "no-matching-atom";
    public static final String REASON_CONDITION_KEY_UNREGISTERED = ConditionBaseline.CODE_KEY_UNREGISTERED;
    public static final String REASON_CONDITION_FIELD_MISSING = ConditionBaseline.CODE_FIELD_MISSING;
    public static final String SESSION_TOKEN_LABEL = "session-token";
    public record PermissionAtom(String actionClass, String resource) {
        public PermissionAtom {
            String bare = AtomNames.bare(actionClass);
            if (!ACTION_CLASSES.contains(bare)) {
                throw new IllegalArgumentException("Unknown actionClass: " + actionClass);
            }
            actionClass = AtomNames.action(bare);
            if (resource == null || resource.isBlank()) {
                resource = "*";
            }
            if (ToolFaceRegistry.isCredentialActionClass(actionClass)
                    && !ToolFaceRegistry.isCanonicalCredentialResource(resource)) {
                throw new IllegalArgumentException(
                        "credential resource must be credential:* or credential:<uuid>: " + resource);
            }
        }
    }
    public record GrantAtom(String actionClass, String resource, String grantId, String grantSource,
                            String originPresetId) {
        public PermissionAtom toPermissionAtom() {
            return new PermissionAtom(actionClass, resource);
        }
    }
    public record PrincipalLevel(String label, List<GrantAtom> atoms) {
        public PrincipalLevel {
            atoms = atoms == null ? List.of() : List.copyOf(atoms);
        }
        public static PrincipalLevel of(String label, Set<PermissionAtom> atoms) {
            if (atoms == null || atoms.isEmpty()) {
                return new PrincipalLevel(label, List.of());
            }
            List<GrantAtom> rows = new ArrayList<>(atoms.size());
            for (PermissionAtom atom : atoms) {
                rows.add(new GrantAtom(atom.actionClass(), atom.resource(), null, null, null));
            }
            return new PrincipalLevel(label, rows);
        }
    }
    public record MissingLevel(int level, String levelLabel, String actionClass, String resource, String reason) {}
    public record MatchedGrant(int level, String levelLabel, String actionClass, String resource,
                               String grantId, String grantSource, String originPresetId) {}
    public record EvaluatedLevel(int level, String label, int atomCount, boolean matched) {}
    public record GrantExplanation(boolean allowed, int deepestMissingLevel, MissingLevel missingAtom,
                                   List<MissingLevel> missingLevels, List<MatchedGrant> matchedGrantRefs,
                                   List<EvaluatedLevel> evaluatedLevels) {
        public GrantExplanation {
            missingLevels = missingLevels == null ? List.of() : List.copyOf(missingLevels);
            matchedGrantRefs = matchedGrantRefs == null ? List.of() : List.copyOf(matchedGrantRefs);
            evaluatedLevels = evaluatedLevels == null ? List.of() : List.copyOf(evaluatedLevels);
        }
        public static GrantExplanation deniedBeforeEvaluation(String reason) {
            MissingLevel miss = new MissingLevel(-1, null, null, null, reason);
            return new GrantExplanation(false, -1, miss, List.of(miss), List.of(), List.of());
        }
    }
    public Set<PermissionAtom> parse(JsonNode permissions) {
        return parse(permissions, false);
    }
    public Set<PermissionAtom> parseStored(JsonNode permissions) {
        return parse(permissions, true);
    }
    private Set<PermissionAtom> parse(JsonNode permissions, boolean skipCapabilityFamily) {
        if (permissions == null || !permissions.isArray()) {
            throw new IllegalArgumentException("permissions must be an atom array");
        }
        Set<PermissionAtom> atoms = new LinkedHashSet<>();
        for (JsonNode atom : permissions) {
            if (!atom.isObject()) {
                throw new IllegalArgumentException("permission atom must be an object");
            }
            atom.propertyNames().forEach(field -> {
                if (!"actionClass".equals(field) && !"resource".equals(field)) {
                    throw new IllegalArgumentException("Unknown permission atom field: " + field);
                }
            });
            JsonNode actionClass = atom.get("actionClass");
            JsonNode resource = atom.get("resource");
            if (actionClass == null || !actionClass.isTextual()
                    || (resource != null && !resource.isTextual())) {
                throw new IllegalArgumentException("permission atom requires string actionClass/resource fields");
            }
            if (skipCapabilityFamily && AtomNames.isCapabilityFamily(actionClass.asText())) {
                continue;
            }
            atoms.add(new PermissionAtom(actionClass.asText(), resource == null ? "*" : resource.asText()));
        }
        return Set.copyOf(atoms);
    }
    public Set<PermissionAtom> union(Collection<AuthorizationGrant> grants) {
        if (grants == null || grants.isEmpty()) {
            return Set.of();
        }
        Set<PermissionAtom> result = new LinkedHashSet<>();
        for (AuthorizationGrant grant : grants) {
            if (grant == null) {
                throw new IllegalArgumentException("grant must not be null");
            }
            result.addAll(parseStored(grant.getPermissions()));
        }
        return Set.copyOf(result);
    }
    public List<GrantAtom> unionAttributed(Collection<AuthorizationGrant> grants) {
        if (grants == null || grants.isEmpty()) {
            return List.of();
        }
        Set<GrantAtom> result = new LinkedHashSet<>();
        for (AuthorizationGrant grant : grants) {
            if (grant == null) {
                throw new IllegalArgumentException("grant must not be null");
            }
            String grantId = grant.getId() == null ? null : grant.getId().toString();
            String grantSource = grant.getSource();
            String originPresetId = GrantSources.ASSIGNED.equals(grantSource)
                    && grant.getOriginPresetId() != null
                            ? grant.getOriginPresetId().toString() : null;
            for (PermissionAtom atom : parseStored(grant.getPermissions())) {
                result.add(new GrantAtom(atom.actionClass(), atom.resource(), grantId, grantSource,
                        originPresetId));
            }
        }
        return List.copyOf(result);
    }
    private java.util.function.Function<String, ResourceIdentity.RootScope> scopeResolver = id -> null;
    public void useScopeResolver(java.util.function.Function<String, ResourceIdentity.RootScope> resolver) {
        this.scopeResolver = resolver == null ? id -> null : resolver;
    }
    public boolean matchesResource(String grantResource, String requestResource, ToolShape shape) {
        if (ResourceNamespaces.mcpChannelRequiresExplicitGrant(grantResource, requestResource)) {
            return false;
        }
        Boolean physical = ResourceIdentity.matchesDeclaration(grantResource, requestResource, scopeResolver);
        if (physical != null) {
            return physical;
        }
        ResourceNamespaces.Matcher matcher = ResourceNamespaces.matcherOf(grantResource);
        if (matcher != null && java.util.Objects.equals(
                ResourceNamespaces.namespaceOf(grantResource),
                ResourceNamespaces.namespaceOf(requestResource))) {
            return ResourceNamespaces.matches(matcher, grantResource, requestResource);
        }
        return LayeredPolicyResolver.matches(grantResource, requestResource, shape);
    }
    public boolean allows(PolicyRequest request, List<Set<PermissionAtom>> principalPath) {
        return allows(request, principalPath, List.of());
    }
    public boolean allows(PolicyRequest request, List<Set<PermissionAtom>> principalPath,
                          List<GrantAtom> sessionTokens) {
        return allows(request, principalPath, sessionTokens, ConditionGate.none());
    }
    public boolean allows(PolicyRequest request, List<Set<PermissionAtom>> principalPath,
                          List<GrantAtom> sessionTokens, ConditionGate conditions) {
        if (principalPath == null) {
            return false;
        }
        List<PrincipalLevel> levels = new ArrayList<>(principalPath.size());
        for (int index = 0; index < principalPath.size(); index++) {
            levels.add(PrincipalLevel.of("level-" + index, principalPath.get(index)));
        }
        return decide(request, levels, sessionTokens, conditions, false).allowed();
    }
    public GrantExplanation explain(PolicyRequest request, List<PrincipalLevel> principalPath) {
        return explain(request, principalPath, List.of());
    }
    public GrantExplanation explain(PolicyRequest request, List<PrincipalLevel> principalPath,
                                    List<GrantAtom> sessionTokens) {
        return explain(request, principalPath, sessionTokens, ConditionGate.none());
    }
    public GrantExplanation explain(PolicyRequest request, List<PrincipalLevel> principalPath,
                                    List<GrantAtom> sessionTokens, ConditionGate conditions) {
        return decide(request, principalPath, sessionTokens, conditions, true);
    }
    private GrantExplanation decide(PolicyRequest request, List<PrincipalLevel> levels,
                                    List<GrantAtom> sessionTokens, ConditionGate conditions,
                                    boolean record) {
        ConditionGate gate = conditions == null ? ConditionGate.none() : conditions;
        if (request == null || request.actionClasses().isEmpty() || request.resources().isEmpty()) {
            return record
                    ? GrantExplanation.deniedBeforeEvaluation(REASON_EMPTY_REQUEST)
                    : new GrantExplanation(false, -1, null, List.of(), List.of(), List.of());
        }
        int levelCount = levels == null ? 0 : levels.size();
        if (levelCount == 0) {
            return record
                    ? GrantExplanation.deniedBeforeEvaluation(REASON_EMPTY_PRINCIPAL_PATH)
                    : new GrantExplanation(false, -1, null, List.of(), List.of(), List.of());
        }
        List<MissingLevel> missing = new ArrayList<>();
        List<MatchedGrant> matched = new ArrayList<>();
        Set<String> matchedKeys = new LinkedHashSet<>();
        String[] labels = new String[levelCount];
        int[] atomCounts = new int[levelCount];
        boolean[] levelMatched = new boolean[levelCount];
        boolean evaluatedAnyPair = false;
        for (int index = 0; index < levelCount; index++) {
            PrincipalLevel level = levels.get(index);
            labels[index] = level == null ? null : level.label();
            atomCounts[index] = level == null ? 0 : level.atoms().size();
            levelMatched[index] = true;
        }
        for (String actionClass : request.actionClasses()) {
            String canonicalAction = AtomNames.action(AtomNames.bare(actionClass));
            boolean known = ACTION_CLASSES.contains(AtomNames.bare(actionClass));
            for (String resource : request.resources()) {
                if (!known) {
                    if (record) {
                        missing.add(new MissingLevel(-1, null, canonicalAction, resource,
                                REASON_UNKNOWN_ACTION_CLASS));
                    }
                    for (int index = 0; index < levelCount; index++) {
                        levelMatched[index] = false;
                    }
                    continue;
                }
                if (resource == null || resource.isBlank()) {
                    if (record) {
                        missing.add(new MissingLevel(-1, null, canonicalAction, resource, REASON_BLANK_RESOURCE));
                    }
                    for (int index = 0; index < levelCount; index++) {
                        levelMatched[index] = false;
                    }
                    continue;
                }
                GrantAtom sessionToken = matchingSessionToken(
                        sessionTokens, canonicalAction, resource, request.shape());
                if (sessionToken != null) {
                    if (record) {
                        String key = "-1|" + canonicalAction + "|" + resource + "|"
                                + sessionToken.grantId() + "|" + sessionToken.grantSource();
                        if (matchedKeys.add(key)) {
                            matched.add(new MatchedGrant(-1, SESSION_TOKEN_LABEL, canonicalAction,
                                    resource, sessionToken.grantId(), sessionToken.grantSource(),
                                    null));
                        }
                    }
                    continue;
                }
                evaluatedAnyPair = true;
                for (int index = 0; index < levelCount; index++) {
                    PrincipalLevel level = levels.get(index);
                    List<GrantAtom> atoms = level == null ? List.of() : level.atoms();
                    boolean hit = false;
                    String conditionFailure = null;
                    for (GrantAtom atom : atoms) {
                        if (!canonicalAction.equals(AtomNames.action(AtomNames.bare(atom.actionClass())))) {
                            continue;
                        }
                        if (!coversResource(canonicalAction, atom.resource(), resource,
                                request.shape())) {
                            continue;
                        }
                        ConditionBaseline.Result gateResult = gate.check(atom.grantId());
                        if (!gateResult.satisfied()) {
                            if (conditionFailure == null && !gateResult.failures().isEmpty()) {
                                conditionFailure = gateResult.failures().get(0).code();
                            }
                            continue;
                        }
                        hit = true;
                        if (record) {
                            String key = index + "|" + canonicalAction + "|" + resource + "|"
                                    + atom.grantId() + "|" + atom.grantSource() + "|"
                                    + atom.originPresetId();
                            if (matchedKeys.add(key)) {
                                matched.add(new MatchedGrant(index, labels[index], canonicalAction,
                                        resource, atom.grantId(), atom.grantSource(),
                                        atom.originPresetId()));
                            }
                        }
                    }
                    if (!hit) {
                        levelMatched[index] = false;
                        if (record) {
                            missing.add(new MissingLevel(index, labels[index], canonicalAction, resource,
                                    conditionFailure != null
                                            ? conditionFailure
                                            : (atoms.isEmpty()
                                                    ? REASON_LEVEL_WITHOUT_GRANTS
                                                    : REASON_NO_MATCHING_ATOM)));
                        }
                    }
                }
            }
        }
        boolean allowed = true;
        for (int index = 0; index < levelCount; index++) {
            if (!levelMatched[index]) {
                allowed = false;
            }
        }
        if (!record) {
            return new GrantExplanation(allowed, -1, null, List.of(), List.of(), List.of());
        }
        List<EvaluatedLevel> evaluated = new ArrayList<>(evaluatedAnyPair ? levelCount : 0);
        if (evaluatedAnyPair) {
            for (int index = 0; index < levelCount; index++) {
                evaluated.add(new EvaluatedLevel(index, labels[index], atomCounts[index], levelMatched[index]));
            }
        }
        int deepest = -1;
        MissingLevel deepestMiss = null;
        for (MissingLevel miss : missing) {
            if (miss.level() >= 0 && miss.level() >= deepest) {
                deepest = miss.level();
                deepestMiss = miss;
            }
        }
        if (deepestMiss == null && !missing.isEmpty()) {
            deepestMiss = missing.get(0);
        }
        return new GrantExplanation(allowed, deepest, deepestMiss, missing, matched, evaluated);
    }
    private GrantAtom matchingSessionToken(List<GrantAtom> sessionTokens, String actionClass,
                                           String resource, ToolShape shape) {
        if (sessionTokens == null || sessionTokens.isEmpty()) {
            return null;
        }
        for (GrantAtom token : sessionTokens) {
            if (token == null || !actionClass.equals(AtomNames.action(AtomNames.bare(token.actionClass())))) {
                continue;
            }
            if (coversResource(actionClass, token.resource(), resource, shape)) {
                return token;
            }
        }
        return null;
    }
    private boolean coversResource(String canonicalAction, String grantResource,
                                   String requestResource, ToolShape shape) {
        if (ResourceNamespaces.isRequestResource(grantResource)) {
            return APPROVE_ACTION.equals(canonicalAction)
                    && requestResource != null && !requestResource.isBlank()
                    && !PermissionAtomCatalog.WILDCARD.equals(requestResource)
                    && !ResourceNamespaces.isRequestResource(requestResource);
        }
        return matchesResource(grantResource, requestResource, shape);
    }
}
