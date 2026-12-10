package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateScope;
import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateView;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.entity.AgentTemplate;
import com.cc01cc.p.xihe.cp.auth.entity.User;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.principal.repository.AgentTemplateRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * task-1926: the template read face that is not the live-row CRUD. Version history and the
 * reference list share one scope predicate with {@code AgentTemplateCrudService#getForCaller}:
 * a caller that can read the live row can read its history and its references, and nothing
 * wider. Splitting this out keeps the CRUD service under the 500-line file gate and puts the
 * "who may read a template" decision in one file rather than two drifting copies.
 */
@Service
public class AgentTemplateReadService {

    private final AgentTemplateRepository templates;
    private final AgentPrincipalRepository principals;
    private final UserRepository users;
    private final RequesterAuthority requesterAuthority;

    public AgentTemplateReadService(AgentTemplateRepository templates,
                                    AgentPrincipalRepository principals,
                                    UserRepository users,
                                    RequesterAuthority requesterAuthority) {
        this.templates = templates;
        this.principals = principals;
        this.users = users;
        this.requesterAuthority = requesterAuthority;
    }

    @Transactional(readOnly = true)
    public List<AgentTemplateView> versionHistory(String actorUserId, UUID templateId) {
        AgentTemplate row = load(templateId);
        requireScopeReadable(parseUuid(actorUserId, "INVALID_ACTOR"),
                new AgentTemplateScope(row.getScope(), row.getScopeId()));
        return templates.findVersions(row.getScope(), row.getScopeId(), row.getName())
                .stream().map(AgentTemplateView::from).toList();
    }

    @Transactional(readOnly = true)
    public TemplateReferences references(String actorUserId, UUID templateId) {
        AgentTemplate row = load(templateId);
        requireScopeReadable(parseUuid(actorUserId, "INVALID_ACTOR"),
                new AgentTemplateScope(row.getScope(), row.getScopeId()));
        List<UUID> ids = principals.findByTemplateId(templateId.toString()).stream()
                .map(AgentPrincipal::getId).toList();
        return new TemplateReferences(templateId, ids.size(), ids);
    }

    public record TemplateReferences(UUID templateId, int count, List<UUID> principalIds) {}

    private AgentTemplate load(UUID templateId) {
        return templates.findById(templateId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "AGENT_TEMPLATE_NOT_FOUND",
                        "Agent template not found"));
    }

    private void requireScopeReadable(UUID actorId, AgentTemplateScope scope) {
        User actor = users.findById(actorId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User not found"));
        switch (scope.name()) {
            case AgentTemplateScope.INSTANCE -> {
                if (!requesterAuthority.holdsActionAtom(actor.getId(),
                        ToolFaceRegistry.ACTION_READ_INSTANCE_CONTENT, null) || scope.id() != null) {
                    throw new ConfigService.ConfigAccessException("Instance template read is not allowed");
                }
            }
            case AgentTemplateScope.USER -> {
                if (!actor.getId().equals(scope.id())) {
                    throw new ConfigService.ConfigAccessException("User template read must target the caller");
                }
            }
            case AgentTemplateScope.WORKSPACE_DEFAULT -> {
                // Shared deployment-wide asset: any authenticated caller can read it.
            }
            case AgentTemplateScope.WORKSPACE -> {
                String tenantWorkspace = TenantContext.getWorkspaceId();
                if (scope.id() == null || tenantWorkspace == null
                        || !scope.id().toString().equals(tenantWorkspace)) {
                    throw new ConfigService.ConfigAccessException("Workspace template read is not allowed");
                }
            }
            default -> throw new ConfigService.ConfigAccessException("Unknown template scope");
        }
    }

    private static UUID parseUuid(String value, String errorCode) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, errorCode,
                    "A valid UUID is required", e);
        }
    }
}
