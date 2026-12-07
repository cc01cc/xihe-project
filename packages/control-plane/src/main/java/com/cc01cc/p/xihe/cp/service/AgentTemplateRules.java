package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateScope;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.credentials.CredentialService;
import com.cc01cc.p.xihe.cp.entity.AgentTemplate;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.repository.AuthorizationGrantRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.util.Set;
import java.util.UUID;

/** task-1914: shape and authority rules shared by template create, update and save-as-template. */
@Service
public final class AgentTemplateRules {

    private static final int MAX_CREDENTIAL_ATOMS = 64;

    private final AuthorizationGrantRepository grants;
    private final GrantIntersectionEvaluator evaluator;
    private final CredentialService credentials;

    public AgentTemplateRules(AuthorizationGrantRepository grants,
                              GrantIntersectionEvaluator evaluator,
                              CredentialService credentials) {
        this.grants = grants;
        this.evaluator = evaluator;
        this.credentials = credentials;
    }

    public void requireGrantArray(JsonNode grantsNode) {
        if (grantsNode == null || !grantsNode.isArray()) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_CONFIG_INVALID",
                    "default_grants must be an array of {actionClass, resource?}");
        }
    }

    public static String validToolMode(String toolMode) {
        String value = toolMode == null || toolMode.isBlank() ? AgentTemplate.TOOL_MODE_NONE : toolMode;
        if (!AgentTemplate.TOOL_MODE_NONE.equals(value) && !AgentTemplate.TOOL_MODE_WORKSPACE.equals(value)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_TEMPLATE",
                    "toolMode must be one of none, workspace");
        }
        return value;
    }

    /**
     * A template's declared atoms are the ceiling a created principal inherits; they must stay
     * inside the writer's own grants. Credential atoms additionally need a canonical resource and,
     * for a concrete id, a credential the writer actually owns.
     */
    public void requireAtomsWithinGrants(UUID actorId, AgentTemplateScope scope, JsonNode atoms) {
        if (atoms == null || atoms.isEmpty()) {
            return;
        }
        Set<GrantIntersectionEvaluator.PermissionAtom> requested = evaluator.parse(atoms);
        UUID workspaceId = AgentTemplateScope.WORKSPACE.equals(scope.name()) ? scope.id() : null;
        Set<GrantIntersectionEvaluator.PermissionAtom> actorPermissions = evaluator.union(
                grants.findBySubjectTypeAndSubjectId(GrantPrincipalPathResolver.USER, actorId));
        long credentialAtoms = requested.stream()
                .filter(p -> ToolFaceRegistry.isCredentialActionClass(p.actionClass())).count();
        if (credentialAtoms > MAX_CREDENTIAL_ATOMS) {
            throw new IllegalArgumentException(
                    "A template may carry at most " + MAX_CREDENTIAL_ATOMS + " credential atoms");
        }
        for (GrantIntersectionEvaluator.PermissionAtom permission : requested) {
            if (ToolFaceRegistry.isCredentialActionClass(permission.actionClass())) {
                if (!ToolFaceRegistry.isCanonicalCredentialResource(permission.resource())) {
                    throw new IllegalArgumentException(
                            "credential resource must be credential:* or credential:<uuid>");
                }
                if (ToolFaceRegistry.isConcreteCredentialResource(permission.resource())) {
                    String id = permission.resource()
                            .substring(ToolFaceRegistry.CREDENTIAL_RESOURCE_PREFIX.length());
                    boolean exists = credentials.existsForOwner("USER", actorId.toString(), id)
                            || (workspaceId != null && credentials.existsForOwner(
                                    "WORKSPACE", workspaceId.toString(), id));
                    if (!exists) {
                        throw new ConfigService.ConfigAccessException(
                                "Credential reference does not exist for the writer: " + permission.resource());
                    }
                }
            }
            if (!coveredBy(permission, actorPermissions)) {
                throw new ConfigService.ConfigAccessException(
                        "Template permissions must be within the writer's current grants");
            }
        }
    }

    private static boolean coveredBy(GrantIntersectionEvaluator.PermissionAtom candidate,
                                     Set<GrantIntersectionEvaluator.PermissionAtom> ceiling) {
        return ceiling.stream().anyMatch(atom -> atom.actionClass().equals(candidate.actionClass())
                && ToolFaceRegistry.resourceCovers(candidate.actionClass(), atom.resource(),
                        candidate.resource()));
    }
}
