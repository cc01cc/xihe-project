package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.agent.model.AgentCloneRequest;
import com.cc01cc.p.xihe.cp.agent.model.AgentSaveAsTemplateRequest;
import com.cc01cc.p.xihe.cp.agent.model.AgentTemplateView;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.ToolFaceRegistry;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

/**
 * task-1914: the two clone modes.
 *
 * <p>{@code mode=template} derives a template from a live principal and creates no Agent.
 * {@code mode=runtime} creates a sibling Agent whose frozen snapshot is the source principal's
 * snapshot, and records {@code cloned_from_principal_id}/{@code clone_root_principal_id}. Neither
 * mode reads memory, calendar, notebook, credential, token, run, session or audit rows, so a clone
 * cannot duplicate private state.</p>
 */
@Service
public class AgentCloneService {

    private final AgentPrincipalRepository principals;
    private final AgentTemplateCrudService templateService;
    private final AgentPrincipalService principalService;

    public AgentCloneService(AgentPrincipalRepository principals,
                             AgentTemplateCrudService templateService,
                             AgentPrincipalService principalService) {
        this.principals = principals;
        this.templateService = templateService;
        this.principalService = principalService;
    }

    @Transactional
    public AgentTemplateView cloneAsTemplate(String actorUserId, UUID principalId, AgentCloneRequest request) {
        requireMode(request, AgentCloneRequest.MODE_TEMPLATE);
        return templateService.saveAsTemplate(actorUserId, principalId,
                new AgentSaveAsTemplateRequest(request.name(), null, null, null));
    }

    @Transactional
    public AgentPrincipal cloneRuntime(String actorUserId, UUID principalId, AgentCloneRequest request) {
        requireMode(request, AgentCloneRequest.MODE_RUNTIME);
        AgentPrincipal source = principals.findById(principalId)
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, "AGENT_PRINCIPAL_NOT_FOUND",
                        "Agent principal not found"));
        JsonNode snapshot = source.getTemplateSnapshot();
        if (snapshot == null || !snapshot.isObject()) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_TEMPLATE_SNAPSHOT_MISSING",
                    "The source principal has no frozen snapshot");
        }
        if (source.getDisabledAt() != null) {
            throw new CpApiException(HttpStatus.CONFLICT, "AGENT_PRINCIPAL_DISABLED",
                    "A disabled principal cannot be cloned");
        }
        UUID cloneRoot = source.getCloneRootPrincipalId() == null
                ? source.getId() : source.getCloneRootPrincipalId();
        String name = request.name() == null || request.name().isBlank() ? source.getName() : request.name();
        String templateId = snapshot.path("templateId").isTextual()
                ? snapshot.path("templateId").asText() : source.getTemplateId();
        return principalService.createClone(actorUserId, name, templateId, snapshot.deepCopy(),
                source.getDefaultModelProvider(), source.getDefaultModelName(), source.getAllowedModels(),
                source.getHooks(), source.getOrigin(), source.getPresetId(), request.presetIds(),
                ToolFaceRegistry.ACTION_MANAGE_WORKSPACE_AGENTS, source.getId(), cloneRoot);
    }

    private static void requireMode(AgentCloneRequest request, String expected) {
        if (request == null || request.mode() == null || !expected.equals(request.mode())) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_CLONE_MODE",
                    "mode must be " + expected);
        }
    }
}
