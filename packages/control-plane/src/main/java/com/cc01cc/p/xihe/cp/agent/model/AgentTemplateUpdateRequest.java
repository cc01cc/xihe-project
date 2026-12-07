package com.cc01cc.p.xihe.cp.agent.model;

import tools.jackson.databind.JsonNode;

/**
 * task-1914: a field-wise template update. Absent fields stay as stored; present fields replace.
 * Scope and preset are immutable — moving a template between scopes or atom sets is a new template
 * with a new version, so an existing principal's frozen snapshot can never silently change ceiling.
 */
public record AgentTemplateUpdateRequest(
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
        JsonNode defaultGrants) {
}
