package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * task-2207: the write/admission gate for a Session grant.
 *
 * <p>Every check answers "is this selection inside the layer above?". A failure is a dedicated
 * 403/409 — never a silent truncation, because a repaired grant would mean the UI showed one
 * selection while the Run used another.</p>
 */
@Component
public class SessionGrantValidator {

    private final SessionGrantPools pools;
    private final AgentPrincipalRepository principals;

    public SessionGrantValidator(SessionGrantPools pools, AgentPrincipalRepository principals) {
        this.pools = pools;
        this.principals = principals;
    }

    public void validate(Session session, SessionGrantService.Selection stored,
                         List<String> effectiveServers) {
        if (session.getWorkspaceId() == null || session.getWorkspaceId().isBlank()) {
            if (stored.mcpServers() != null || stored.toolNames() != null
                    || stored.skillIds() != null || stored.credentialIds() != null) {
                throw new CpApiException(HttpStatus.CONFLICT, "TOOL_GRANT_OUT_OF_BOUNDS",
                        "A workspace-less Session has no workspace pool to grant from");
            }
            return;
        }
        UUID workspaceId = UUID.fromString(session.getWorkspaceId());
        UUID userId = SessionGrantJson.uuidOrNull(session.getUserId());
        UUID principalId = pools.sessionPrincipal(session);
        SessionGrantPools.ToolBaseline baseline = pools.toolBaseline(principalId);

        if (stored.mcpServers() != null) {
            Set<String> pool = Set.copyOf(pools.workspacePool(workspaceId));
            List<String> outside = stored.mcpServers().stream().filter(name -> !pool.contains(name)).toList();
            if (!outside.isEmpty()) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "TOOL_GRANT_OUT_OF_BOUNDS",
                        "MCP servers outside this workspace's pool: " + String.join(", ", outside));
            }
        }
        if (baseline.serverRestricted()) {
            List<String> outside = effectiveServers.stream()
                    .filter(name -> !baseline.servers().contains(name)).toList();
            if (!outside.isEmpty()) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "AGENT_TEMPLATE_TOOL_BOUND_EXCEEDED",
                        "The Agent template does not allow these MCP servers: "
                                + String.join(", ", outside));
            }
        }
        if (stored.toolNames() != null && baseline.toolRestricted()) {
            List<String> outside = stored.toolNames().stream()
                    .filter(name -> !baseline.tools().contains(name)).toList();
            if (!outside.isEmpty()) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "AGENT_TEMPLATE_TOOL_BOUND_EXCEEDED",
                        "The Agent template does not allow these tools: "
                                + String.join(", ", outside));
            }
        }
        if (stored.skillIds() != null) {
            List<UUID> allowed = pools.skillsAfterTemplateBaseline(
                    pools.boundSkillIds(principalId, userId, workspaceId),
                    principalId, userId, workspaceId);
            List<String> outside = stored.skillIds().stream().filter(id -> !allowed.contains(id))
                    .map(UUID::toString).toList();
            if (!outside.isEmpty()) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "SKILL_GRANT_OUT_OF_BOUNDS",
                        "Skills outside this Agent's bound set: " + String.join(", ", outside));
            }
        }
        if (stored.credentialIds() != null) {
            List<UUID> usable = pools.usableCredentialIds(principalId, session.getUserId(), workspaceId);
            List<String> outside = stored.credentialIds().stream()
                    .filter(id -> !usable.contains(id)).map(UUID::toString).toList();
            if (!outside.isEmpty()) {
                throw new CpApiException(HttpStatus.FORBIDDEN, "CREDENTIAL_GRANT_OUT_OF_BOUNDS",
                        "Credentials not usable by this Session: " + String.join(", ", outside));
            }
        }
    }

    /** {@code allowedModels = null} means unrestricted; an empty list means no model. */
    public void requireModelAllowed(String principalId, String provider, String model) {
        UUID id = SessionGrantJson.uuidOrNull(principalId);
        if (id == null || provider == null || model == null) {
            return;
        }
        AgentPrincipal principal = principals.findById(id).orElse(null);
        if (principal == null) {
            return;
        }
        JsonNode allowed = principal.getAllowedModels();
        if (allowed == null || allowed.isNull() || !allowed.isArray() || allowed.isEmpty()) {
            return;
        }
        for (JsonNode entry : allowed) {
            if (provider.equals(entry.path("provider").asText())
                    && model.equals(entry.path("model").asText())) {
                return;
            }
        }
        throw new CpApiException(HttpStatus.FORBIDDEN, "MODEL_NOT_ALLOWED_BY_PRINCIPAL",
                "The Agent principal does not allow " + provider + "/" + model);
    }
}
