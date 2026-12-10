package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.util.JacksonNodeExit;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The single wire projection for the principal read/create/document views. Agent principals are
 * organization members: {@code origin} distinguishes the builtin system preset from an ordinary
 * member, and no second management field is projected.
 */
public final class AgentPrincipalWireView {

    private AgentPrincipalWireView() {}

    /** {@code AgentPrincipalCreateView}: the create echo plus the presets actually written. */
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
        // PLAN-0629 M1 (Lead ruling 2026-11-02): a create always answers with the memory policy too
        // (null = off), so the caller learns immediately whether memory is on for the new subject.
        result.put("contextPolicy",
                JacksonNodeExit.toDocument(objectMapper, principal.getContextPolicy()));
        // task-974 / R35: the persisted persona of the frozen snapshot (null = unset/cleared).
        result.put("systemPrompt", principal.getTemplateSnapshot().path("systemPrompt").isTextual()
                ? principal.getTemplateSnapshot().path("systemPrompt").asText() : null);
        result.put("presetIds", presetIds);
        return result;
    }

    /** One {@code AgentPrincipalView} row (list member). */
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
        // PLAN-0629 M1 (D29-21): the subject's memory policy is part of the principal view.
        result.put("contextPolicy", JacksonNodeExit.toDocument(objectMapper, view.contextPolicy()));
        // task-974 / R35: only the persona key is projected; the rest of the frozen snapshot stays
        // CP-owned and is deliberately not exposed.
        result.put("systemPrompt", view.systemPrompt());
        // task-1889: target-side consent is part of the governance read, not a workspace setting.
        result.put("acceptsDelegation", view.acceptsDelegation());
        result.put("dataPartition", view.dataPartition());
        result.put("contentVisibilityPolicy", view.contentVisibilityPolicy());
        return result;
    }

    /** {@code AgentPrincipalUpdateView}: the persisted documents, never the caller's raw input. */
    public static Map<String, Object> documentsView(UUID principalId,
            AgentPrincipalService.PrincipalSettings stored, ObjectMapper objectMapper) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("principalId", principalId);
        result.put("hooks", JacksonNodeExit.toDocument(objectMapper, stored.hooks()));
        result.put("contextPolicy", JacksonNodeExit.toDocument(objectMapper, stored.contextPolicy()));
        result.put("delegationPolicy", JacksonNodeExit.toDocument(objectMapper, stored.delegationPolicy()));
        // task-413: the model-intent triple is echoed from the row too, so the edit face can render
        // persisted state (including a merge that kept one half) without a second read.
        result.put("defaultModelProvider", stored.defaultModelProvider());
        result.put("defaultModelName", stored.defaultModelName());
        result.put("allowedModels", JacksonNodeExit.toDocument(objectMapper, stored.allowedModels()));
        result.put("systemPrompt", stored.systemPrompt());
        result.put("acceptsDelegation", stored.acceptsDelegation());
        return result;
    }
}
