package com.cc01cc.p.xihe.cp.agent.model;

import tools.jackson.databind.JsonNode;

import java.util.UUID;

/**
 * task-1914: one template definition as supplied by a caller. {@code scope}/{@code scopeId} are
 * checked against the authenticated actor by the service, never trusted from the body alone.
 */
public record AgentTemplateCreateRequest(
        String scope,
        UUID scopeId,
        String name,
        String description,
        String persona,
        String systemPrompt,
        JsonNode modelIntent,
        String toolMode,
        JsonNode allowedTools,
        JsonNode allowedSkills,
        JsonNode hooks,
        JsonNode contextPolicy,
        JsonNode delegationPolicy,
        JsonNode defaultGrants,
        UUID presetId) {
}
