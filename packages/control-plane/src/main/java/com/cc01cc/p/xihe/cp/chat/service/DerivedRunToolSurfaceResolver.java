package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.principal.entity.AgentPrincipal;
import com.cc01cc.p.xihe.cp.policy.ContextPolicyValidator;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import tools.jackson.databind.JsonNode;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class DerivedRunToolSurfaceResolver {
    private static final Logger logger = LoggerFactory.getLogger(DerivedRunToolSurfaceResolver.class);
    public static final String CONTEXT_POLICY_KEY =
            ContextPolicyValidator.DERIVED_RUN_TOOL_MODE_KEY;
    private static final Set<String> ALLOWED = ContextPolicyValidator.DERIVED_RUN_TOOL_MODES;
    private final AgentPrincipalRepository agentPrincipalRepository;
    public DerivedRunToolSurfaceResolver(AgentPrincipalRepository agentPrincipalRepository) {
        this.agentPrincipalRepository = agentPrincipalRepository;
    }
    public record Resolution(boolean granted, String toolMode, String reason) {
    }
    public Resolution resolve(UUID principalId) {
        if (principalId == null) {
            return unwired("null_principal", null);
        }
        Optional<AgentPrincipal> found = agentPrincipalRepository.findById(principalId);
        if (found.isEmpty()) {
            return unwired("principal_absent", principalId);
        }
        JsonNode policy = found.get().getContextPolicy();
        if (policy == null || policy.isNull() || !policy.isObject()) {
            return notGranted(principalId);
        }
        JsonNode value = policy.get(CONTEXT_POLICY_KEY);
        if (value == null || value.isNull()) {
            return notGranted(principalId);
        }
        if (!value.isTextual()) {
            return unwired("invalid_value_type", principalId);
        }
        String mode = value.asText().trim();
        if (!ALLOWED.contains(mode)) {
            return unwired("invalid_value", principalId);
        }
        logger.info("[LIFECYCLE] service=cp event=derived_tool_surface outcome=granted principalId={}"
                + " toolMode={} source=context_policy.{}", principalId, mode, CONTEXT_POLICY_KEY);
        return new Resolution(true, mode, "granted");
    }
    private Resolution notGranted(UUID principalId) {
        logger.info("[LIFECYCLE] service=cp event=derived_tool_surface outcome=not_granted"
                + " reason=no_key principalId={} key=context_policy.{}", principalId, CONTEXT_POLICY_KEY);
        return new Resolution(false, null, "no_key");
    }
    private Resolution unwired(String reason, UUID principalId) {
        logger.warn("[LIFECYCLE] service=cp event=derived_tool_surface outcome=unwired reason={}"
                + " principalId={}", reason, principalId);
        return new Resolution(false, null, reason);
    }
}
