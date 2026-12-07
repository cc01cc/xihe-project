package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateScope;
import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.entity.AgentTemplate;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.UUID;

/** task-1926: row copy and audit helpers kept out of the already-large CRUD service. */
final class AgentTemplateWriteSupport {

    private AgentTemplateWriteSupport() {}

    static AgentTemplate copy(AgentTemplate source, UUID actorId, String createdFrom) {
        AgentTemplate copy = new AgentTemplate();
        copy.setScope(source.getScope());
        copy.setScopeId(source.getScopeId());
        copy.setCategory(source.getCategory());
        copy.setTemplateKind(source.getTemplateKind());
        copy.setName(source.getName());
        copy.setDescription(source.getDescription());
        copy.setPersona(source.getPersona());
        copy.setSystemPrompt(source.getSystemPrompt());
        copy.setModelIntent(source.getModelIntent() == null ? null : source.getModelIntent().deepCopy());
        copy.setToolMode(source.getToolMode());
        copy.setAllowedTools(source.getAllowedTools() == null ? null : source.getAllowedTools().deepCopy());
        copy.setAllowedSkills(source.getAllowedSkills() == null ? null : source.getAllowedSkills().deepCopy());
        copy.setHooks(source.getHooks() == null ? null : source.getHooks().deepCopy());
        copy.setContextPolicy(source.getContextPolicy() == null ? null : source.getContextPolicy().deepCopy());
        copy.setDelegationPolicy(source.getDelegationPolicy() == null
                ? null : source.getDelegationPolicy().deepCopy());
        copy.setDefaultGrants(source.getDefaultGrants() == null ? null : source.getDefaultGrants().deepCopy());
        copy.setPresetId(source.getPresetId());
        copy.setEnabled(source.isEnabled());
        copy.setTriggerSubscriptions(source.getTriggerSubscriptions() == null
                ? null : source.getTriggerSubscriptions().deepCopy());
        copy.setStatus(AgentTemplate.STATUS_ACTIVE);
        copy.setCreatedFrom(createdFrom);
        copy.setCreatedBy(actorId);
        copy.setSourcePrincipalId(source.getSourcePrincipalId());
        return copy;
    }

    static void recordAudit(AuditLogger audit, ObjectMapper objectMapper, UUID actorId,
                            String action, AgentTemplateScope scope, AgentTemplate row,
                            UUID previousTemplateId, Long referencedByCount) {
        ObjectNode details = objectMapper.createObjectNode();
        details.put("authorizationAction", ToolFaceRegistry.ACTION_CREATE_TEMPLATE);
        details.put("scope", scope.name());
        if (scope.id() != null) {
            details.put("scopeId", scope.id().toString());
        }
        details.put("templateId", row.getId().toString());
        details.put("presetId", row.getPresetId().toString());
        details.put("version", row.getVersion());
        if (previousTemplateId != null) {
            details.put("previousTemplateId", previousTemplateId.toString());
        }
        if (referencedByCount != null) {
            details.put("referencedByCount", referencedByCount);
        }
        audit.recordDurableChange(actorId.toString(),
                AgentTemplateScope.WORKSPACE.equals(scope.name()) ? scope.id().toString() : null,
                action, "agent_template", row.getId().toString(), details.toString());
    }
}
