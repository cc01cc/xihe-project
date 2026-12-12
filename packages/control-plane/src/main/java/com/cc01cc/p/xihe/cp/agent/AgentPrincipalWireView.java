package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.util.JacksonNodeExit;
import tools.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class AgentPrincipalWireView {
    private AgentPrincipalWireView() {}
    public static Map<String, Object> createView(AgentPrincipal principal, List<UUID> presetIds,
            ObjectMapper objectMapper) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("principalId", principal.getId());
        result.put("templateId", principal.getTemplateId());
        result.put("templateName", principal.getTemplateSnapshot().path("templateName").isTextual()
                ? principal.getTemplateSnapshot().path("templateName").asText() : null);
        result.put("createdAt", principal.getCreatedAt().toString());
        result.put("origin", principal.getOrigin());
        result.put("dataPartition", principal.getDataPartition());
        result.put("contentVisibilityPolicy", principal.getContentVisibilityPolicy());
        result.put("defaultModelProvider", principal.getDefaultModelProvider());
        result.put("defaultModelName", principal.getDefaultModelName());
        result.put("allowedModels", JacksonNodeExit.toDocument(objectMapper, principal.getAllowedModels()));
        result.put("hooks", JacksonNodeExit.toDocument(objectMapper, principal.getHooks()));
        result.put("contextPolicy",
                JacksonNodeExit.toDocument(objectMapper, principal.getContextPolicy()));
        result.put("systemPrompt", principal.getTemplateSnapshot().path("systemPrompt").isTextual()
                ? principal.getTemplateSnapshot().path("systemPrompt").asText() : null);
        result.put("presetIds", presetIds);
        return result;
    }
    public static Map<String, Object> principalView(AgentPrincipalService.AgentPrincipalView view,
            ObjectMapper objectMapper) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("principalId", view.principalId());
        result.put("name", view.name());
        result.put("templateId", view.templateId());
        result.put("templateName", view.templateName());
        result.put("createdAt", view.createdAt() == null ? null : view.createdAt().toString());
        result.put("origin", view.origin());
        result.put("defaultModelProvider", view.defaultModelProvider());
        result.put("defaultModelName", view.defaultModelName());
        result.put("allowedModels", JacksonNodeExit.toDocument(objectMapper, view.allowedModels()));
        result.put("disabledAt", view.disabledAt() == null ? null : view.disabledAt().toString());
        result.put("hooks", JacksonNodeExit.toDocument(objectMapper, view.hooks()));
        result.put("contextPolicy", JacksonNodeExit.toDocument(objectMapper, view.contextPolicy()));
        result.put("systemPrompt", view.systemPrompt());
        result.put("acceptsDelegation", view.acceptsDelegation());
        result.put("dataPartition", view.dataPartition());
        result.put("contentVisibilityPolicy", view.contentVisibilityPolicy());
        return result;
    }
    public static Map<String, Object> documentsView(UUID principalId,
            AgentPrincipalService.PrincipalSettings stored, ObjectMapper objectMapper) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("principalId", principalId);
        result.put("hooks", JacksonNodeExit.toDocument(objectMapper, stored.hooks()));
        result.put("contextPolicy", JacksonNodeExit.toDocument(objectMapper, stored.contextPolicy()));
        result.put("delegationPolicy", JacksonNodeExit.toDocument(objectMapper, stored.delegationPolicy()));
        result.put("defaultModelProvider", stored.defaultModelProvider());
        result.put("defaultModelName", stored.defaultModelName());
        result.put("allowedModels", JacksonNodeExit.toDocument(objectMapper, stored.allowedModels()));
        result.put("systemPrompt", stored.systemPrompt());
        result.put("acceptsDelegation", stored.acceptsDelegation());
        return result;
    }
}
