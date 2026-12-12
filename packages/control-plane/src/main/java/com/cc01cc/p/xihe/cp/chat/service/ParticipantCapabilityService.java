package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.principal.service.PrincipalCapSupport;
import com.cc01cc.p.xihe.cp.auth.CapabilityProjectionService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.policy.GrantIntersectionEvaluator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

@Service
public class ParticipantCapabilityService {
    private final AgentPrincipalService agentPrincipalService;
    private final CapabilityProjectionService capabilityProjectionService;
    public ParticipantCapabilityService(AgentPrincipalService agentPrincipalService,
                                        CapabilityProjectionService capabilityProjectionService) {
        this.agentPrincipalService = agentPrincipalService;
        this.capabilityProjectionService = capabilityProjectionService;
    }
    @Transactional(readOnly = true, noRollbackFor = CpApiException.class)
    public JsonNode resolveParticipantCap(SessionParticipantService.Responder responder,
                                          UUID workspaceId) {
        if (responder == null || workspaceId == null) {
            return null;
        }
        if ("AGENT".equals(responder.principalKind())) {
            return agentPrincipalService.resolveCapFor(responder.principalId(), workspaceId);
        }
        CapabilityProjectionService.SelfPermissions self =
                capabilityProjectionService.permissionsFor(responder.principalId());
        ArrayNode cap = JsonNodeFactory.instance.arrayNode();
        for (CapabilityProjectionService.WorkspacePermissions workspace : self.workspaces()) {
            if (!workspaceId.toString().equals(workspace.workspaceId())) {
                continue;
            }
            for (CapabilityProjectionService.AtomView atom : workspace.permissions()) {
                ObjectNode node = cap.addObject();
                node.put("actionClass", atom.actionClass());
                if (atom.resource() != null) {
                    node.put("resource", atom.resource());
                }
            }
            break;
        }
        return cap;
    }
    public JsonNode intersectCapWithCeiling(JsonNode cap, JsonNode ceiling) {
        if (cap == null || ceiling == null) {
            return JsonNodeFactory.instance.arrayNode();
        }
        try {
            PrincipalCapSupport support = new PrincipalCapSupport(agentPrincipalService);
            Set<GrantIntersectionEvaluator.PermissionAtom> allowed = support.parsePermissions(cap);
            Set<GrantIntersectionEvaluator.PermissionAtom> ceilingAtoms = support.parsePermissions(ceiling);
            Set<GrantIntersectionEvaluator.PermissionAtom> effective = new LinkedHashSet<>();
            for (GrantIntersectionEvaluator.PermissionAtom atom : allowed) {
                if (support.isCoveredBy(atom, ceilingAtoms)) {
                    effective.add(atom);
                }
            }
            return support.toJson(effective);
        } catch (RuntimeException unreadable) {
            return JsonNodeFactory.instance.arrayNode();
        }
    }
}
