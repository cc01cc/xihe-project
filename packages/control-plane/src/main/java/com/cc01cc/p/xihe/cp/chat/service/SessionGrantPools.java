package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.credentials.entity.Credential;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.mcp.WorkspaceMcpScopeService;
import com.cc01cc.p.xihe.cp.policy.CredentialUseCap;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.credentials.repository.CredentialRepository;
import com.cc01cc.p.xihe.cp.skill.Skill;
import com.cc01cc.p.xihe.cp.skill.SkillBinding;
import com.cc01cc.p.xihe.cp.skill.SkillBindingRepository;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * task-2207: the upper-layer pools and baselines the Session grant is intersected with.
 *
 * <p>Read-only on purpose: nothing here writes, and nothing here decides what a Run sees. The
 * Session grant service combines these answers; keeping them in one place is what prevents a
 * second copy of "what is the workspace pool" or "what did the template allow".</p>
 */
@Component
public class SessionGrantPools {

    private static final UUID NIL = new UUID(0L, 0L);

    private final WorkspaceMcpScopeService workspaceMcp;
    private final AgentPrincipalRepository principals;
    private final AgentPrincipalService principalService;
    private final SkillBindingRepository skillBindings;
    private final CredentialRepository credentials;
    private final SessionParticipantService participants;

    public SessionGrantPools(WorkspaceMcpScopeService workspaceMcp,
                             AgentPrincipalRepository principals,
                             AgentPrincipalService principalService,
                             SkillBindingRepository skillBindings,
                             CredentialRepository credentials,
                             SessionParticipantService participants) {
        this.workspaceMcp = workspaceMcp;
        this.principals = principals;
        this.principalService = principalService;
        this.skillBindings = skillBindings;
        this.credentials = credentials;
        this.participants = participants;
    }

    /** The workspace's effective MCP server names (the layer-2 pool). */
    public List<String> workspacePool(UUID workspaceId) {
        if (workspaceId == null) {
            return List.of();
        }
        return workspaceMcp.effective(workspaceId.toString()).servers().stream()
                .filter(WorkspaceMcpScopeService.EffectiveServer::enabled)
                .map(WorkspaceMcpScopeService.EffectiveServer::name)
                .toList();
    }

    /** The Agent template's tool baseline (layer 3), as an intersection constraint. */
    public record ToolBaseline(Set<String> servers, Set<String> tools,
                               boolean serverRestricted, boolean toolRestricted) {
    }

    public ToolBaseline toolBaseline(UUID principalId) {
        if (principalId == null) {
            return new ToolBaseline(Set.of(), Set.of(), false, false);
        }
        AgentPrincipal principal = principals.findById(principalId).orElse(null);
        JsonNode snapshot = principal == null ? null : principal.getTemplateSnapshot();
        JsonNode raw = snapshot == null ? null : snapshot.path("allowedTools");
        if (raw == null || raw.isMissingNode() || raw.isNull()) {
            return new ToolBaseline(Set.of(), Set.of(), false, false);
        }
        LinkedHashSet<String> servers = new LinkedHashSet<>();
        LinkedHashSet<String> tools = new LinkedHashSet<>();
        boolean serverRestricted = false;
        boolean toolRestricted = false;
        if (raw.isArray()) {
            for (JsonNode entry : raw) {
                if (!entry.isTextual() || entry.asText().isBlank()) {
                    throw invalidBaseline("allowedTools entries must be non-blank strings");
                }
                String value = entry.asText().trim();
                if (value.startsWith("mcp:") || value.startsWith("server:")) {
                    servers.add(value.substring(value.indexOf(':') + 1));
                    serverRestricted = true;
                } else {
                    tools.add(value.startsWith("tool:") ? value.substring(5) : value);
                    toolRestricted = true;
                }
            }
            return new ToolBaseline(servers, tools, serverRestricted, toolRestricted);
        }
        if (raw.isObject()) {
            JsonNode serverNode = raw.path("servers");
            JsonNode toolNode = raw.path("tools");
            if (serverNode.isArray()) {
                serverNode.forEach(node -> {
                    if (!node.isTextual() || node.asText().isBlank()) {
                        throw invalidBaseline("allowedTools.servers entries must be non-blank strings");
                    }
                    servers.add(node.asText().trim());
                });
                serverRestricted = true;
            }
            if (toolNode.isArray()) {
                toolNode.forEach(node -> {
                    if (!node.isTextual() || node.asText().isBlank()) {
                        throw invalidBaseline("allowedTools.tools entries must be non-blank strings");
                    }
                    tools.add(node.asText().trim());
                });
                toolRestricted = true;
            }
            return new ToolBaseline(servers, tools, serverRestricted, toolRestricted);
        }
        throw invalidBaseline("allowedTools must be an array, an object or null");
    }

    static CpApiException invalidBaseline(String detail) {
        return new CpApiException(HttpStatus.CONFLICT, "SESSION_GRANT_INVALID_BASELINE", detail);
    }

    /** Every skill bound to this subject pair, deduped in the repository's frozen priority order. */
    public List<UUID> boundSkillIds(UUID principalId, UUID userId, UUID workspaceId) {
        if (workspaceId == null || (principalId == null && userId == null)) {
            return List.of();
        }
        LinkedHashSet<UUID> ids = new LinkedHashSet<>();
        for (Object[] row : skillBindings.findResolvable(
                principalId == null ? NIL : principalId, userId == null ? NIL : userId, workspaceId)) {
            ids.add(((SkillBinding) row[0]).getSkillId());
        }
        return List.copyOf(ids);
    }

    /** The bound set intersected with the Agent template's {@code allowedSkills}. */
    public List<UUID> skillsAfterTemplateBaseline(List<UUID> bound, UUID principalId, UUID userId,
                                                  UUID workspaceId) {
        JsonNode allowed = skillBaseline(principalId);
        if (allowed == null) {
            return bound;
        }
        List<UUID> kept = new ArrayList<>();
        for (UUID id : bound) {
            if (skillAllowed(allowed, id, principalId, userId, workspaceId)) {
                kept.add(id);
            }
        }
        return kept;
    }

    /** Credentials this subject may use, after the exact {@code credential_use} cap. */
    public List<UUID> usableCredentialIds(UUID principalId, String userId, UUID workspaceId) {
        List<Credential> candidates = new ArrayList<>();
        if (userId != null) {
            candidates.addAll(credentials.findByOwnerTypeAndOwnerIdAndDeletedAtIsNullOrderByCreatedAtDesc(
                    Credential.OWNER_USER, userId));
        }
        if (workspaceId != null) {
            candidates.addAll(credentials.findByOwnerTypeAndOwnerIdAndDeletedAtIsNullOrderByCreatedAtDesc(
                    Credential.OWNER_WORKSPACE, workspaceId.toString()));
        }
        candidates.addAll(credentials.findByOwnerTypeAndOwnerIdIsNullAndDeletedAtIsNullOrderByCreatedAtDesc(
                Credential.OWNER_INSTANCE));
        JsonNode cap = null;
        if (principalId != null && workspaceId != null) {
            try {
                cap = principalService.resolveCapFor(principalId, workspaceId);
            } catch (RuntimeException unreadable) {
                cap = null;
            }
        }
        List<UUID> ids = new ArrayList<>();
        for (Credential credential : candidates) {
            if (cap != null && !CredentialUseCap.grants(cap, credential.getId().toString())) {
                continue;
            }
            ids.add(credential.getId());
        }
        return ids;
    }

    /** The Session's default-TO Agent principal, or null when the responder is a human. */
    public UUID sessionPrincipal(Session session) {
        try {
            SessionParticipantService.Responder responder =
                    participants.responderFor(session.getId(), null);
            return responder == null ? null : responder.principalId();
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    private JsonNode skillBaseline(UUID principalId) {
        if (principalId == null) {
            return null;
        }
        AgentPrincipal principal = principals.findById(principalId).orElse(null);
        JsonNode snapshot = principal == null ? null : principal.getTemplateSnapshot();
        JsonNode raw = snapshot == null ? null : snapshot.path("allowedSkills");
        if (raw == null || raw.isMissingNode() || raw.isNull()) {
            return null;
        }
        if (!raw.isArray()) {
            throw invalidBaseline("allowedSkills must be an array or null");
        }
        return raw;
    }

    private boolean skillAllowed(JsonNode allowed, UUID skillId, UUID principalId, UUID userId,
                                 UUID workspaceId) {
        for (JsonNode entry : allowed) {
            if (!entry.isTextual() || entry.asText().isBlank()) {
                throw invalidBaseline("allowedSkills entries must be non-blank strings");
            }
            String value = entry.asText().trim();
            UUID asId = SessionGrantJson.uuidOrNull(value);
            if (asId != null && asId.equals(skillId)) {
                return true;
            }
            if (asId == null && skillName(skillId, principalId, userId, workspaceId)
                    .map(name -> name.equalsIgnoreCase(value)).orElse(false)) {
                return true;
            }
        }
        return false;
    }

    private Optional<String> skillName(UUID skillId, UUID principalId, UUID userId, UUID workspaceId) {
        for (Object[] row : skillBindings.findResolvable(
                principalId == null ? NIL : principalId, userId == null ? NIL : userId, workspaceId)) {
            if (skillId.equals(((SkillBinding) row[0]).getSkillId())) {
                return Optional.of(((Skill) row[1]).getName());
            }
        }
        return Optional.empty();
    }
}
