package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Persona revision reads, snapshots and prompt normalisation. */
final class AgentPersonaSupport {
    private static final Logger logger = LoggerFactory.getLogger(AgentPrincipalService.class);
    private final AgentPrincipalService owner;
    private final AgentPrincipalRepository agentPrincipalRepository;

    AgentPersonaSupport(AgentPrincipalService owner, AgentPrincipalRepository agentPrincipalRepository) {
        this.owner = owner;
        this.agentPrincipalRepository = agentPrincipalRepository;
    }
    List<AgentPrincipalService.PersonaRevision> readPersonaRevisions(UUID principalId) {
        AgentPrincipal principal = agentPrincipalRepository.findById(principalId)
                .orElseThrow(AgentPersonaSupport::principalNotFound);
        return readPersonaRevisions(principal);
    }
    List<AgentPrincipalService.PersonaRevision> readPersonaRevisions(AgentPrincipal principal) {
        ObjectNode snapshot = snapshot(principal);
        ensureInitialPersonaRevision(snapshot, principal,
                optionalText(snapshot, "systemPrompt"));
        JsonNode revisions = snapshot.path("personaRevisions");
        List<AgentPrincipalService.PersonaRevision> result = new java.util.ArrayList<>();
        if (revisions.isArray()) {
            for (JsonNode revision : revisions) {
                result.add(new AgentPrincipalService.PersonaRevision(
                        revision.path("revision").asInt(),
                        revision.has("systemPrompt") && revision.get("systemPrompt").isTextual()
                                ? revision.get("systemPrompt").asText() : null,
                        revision.path("createdAt").asText(""),
                        revision.path("createdBy").asText("")));
            }
        }
        result.sort(java.util.Comparator.comparingInt(AgentPrincipalService.PersonaRevision::revision).reversed());
        return List.copyOf(result);
    }
    static ObjectNode snapshot(AgentPrincipal principal) {
        JsonNode raw = principal.getTemplateSnapshot();
        return raw != null && raw.isObject()
                ? ((ObjectNode) raw).deepCopy()
                : tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
    }
    static void ensureInitialPersonaRevision(ObjectNode snapshot, AgentPrincipal principal,
                                                     String currentPrompt) {
        if (!snapshot.hasNonNull("personaId")) {
            snapshot.put("personaId", UUID.randomUUID().toString());
        }
        ArrayNode revisions = snapshot.withArray("personaRevisions");
        if (!revisions.isEmpty()) {
            if (!snapshot.has("personaRevision")) {
                snapshot.put("personaRevision",
                        revisions.get(revisions.size() - 1).path("revision").asInt(1));
            }
            return;
        }
        String prompt = currentPrompt == null
                ? optionalText(snapshot, "systemPrompt") : currentPrompt;
        snapshot.put("personaRevision", 1);
        ObjectNode first = revisions.addObject();
        first.put("revision", 1);
        if (prompt == null) {
            first.putNull("systemPrompt");
        } else {
            first.put("systemPrompt", prompt);
        }
        first.put("createdAt", principal.getCreatedAt() == null
                ? Instant.now().toString() : principal.getCreatedAt().toString());
        first.put("createdBy", principal.getCreatedByUserId() == null
                ? "" : principal.getCreatedByUserId());
    }
    static String normalizePersonaPrompt(String value) {
        return value == null || value.isBlank() ? null : value;
    }
    static String optionalText(JsonNode node, String field) {
        if (node == null || node.path(field).isMissingNode() || !node.path(field).isTextual()) {
            return null;
        }
        String value = node.path(field).asText();
        return value.isBlank() ? null : value;
    }
    static CpApiException principalNotFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                "Agent principal not found");
    }
}
