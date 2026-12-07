package com.cc01cc.p.xihe.cp.agent.model;

import com.cc01cc.p.xihe.cp.entity.AgentTemplate;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

/**
 * task-1914: the wire view of one template row. It intentionally exposes identifiers and
 * configuration fields only — no memory, calendar, token, run or session state can be expressed
 * here, so "a template carries configuration only" is true on the read face as well.
 */
public record AgentTemplateView(
        UUID id,
        String scope,
        UUID scopeId,
        String category,
        String templateKind,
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
        UUID presetId,
        int version,
        String status,
        String createdFrom,
        UUID sourcePrincipalId,
        UUID createdBy,
        Instant createdAt,
        Instant updatedAt) {

    public static AgentTemplateView from(AgentTemplate t) {
        return new AgentTemplateView(
                t.getId(), t.getScope(), t.getScopeId(), t.getCategory(), t.getTemplateKind(),
                t.getName(), t.getDescription(), t.getPersona(), t.getSystemPrompt(),
                t.getModelIntent(), t.getToolMode(), t.getAllowedTools(), t.getAllowedSkills(),
                t.getHooks(), t.getContextPolicy(), t.getDelegationPolicy(), t.getDefaultGrants(),
                t.getPresetId(), t.getVersion(), t.getStatus(), t.getCreatedFrom(),
                t.getSourcePrincipalId(), t.getCreatedBy(), t.getCreatedAt(), t.getUpdatedAt());
    }
}
