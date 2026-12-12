package com.cc01cc.p.xihe.cp.agent.model;

import tools.jackson.databind.JsonNode;

public record AgentTemplateUpdateRequest(
        String description,
        String persona,
        String systemPrompt,
        JsonNode modelIntent,
        JsonNode allowedTools,
        JsonNode allowedSkills,
        JsonNode hooks,
        JsonNode contextPolicy,
        JsonNode delegationPolicy,
        JsonNode defaultGrants) {
}
