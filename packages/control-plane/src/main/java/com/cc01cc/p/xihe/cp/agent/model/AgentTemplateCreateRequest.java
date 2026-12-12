package com.cc01cc.p.xihe.cp.agent.model;

import tools.jackson.databind.JsonNode;
import java.util.UUID;

public record AgentTemplateCreateRequest(
        String scope,
        UUID scopeId,
        String name,
        String description,
        String persona,
        String systemPrompt,
        JsonNode modelIntent,
        JsonNode allowedTools,
        JsonNode allowedSkills,
        JsonNode hooks,
        JsonNode contextPolicy,
        JsonNode delegationPolicy,
        JsonNode defaultGrants,
        UUID presetId) {
}
