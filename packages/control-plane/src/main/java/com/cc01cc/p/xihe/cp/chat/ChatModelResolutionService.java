package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnection;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.util.List;
import java.util.UUID;

@Service
public class ChatModelResolutionService {
    private static final Logger logger = LoggerFactory.getLogger(ChatModelResolutionService.class);
    public record Resolution(String provider, String model, String providerConnectionId,
                             Long connectionRevision, String source) {}
    private final AgentPrincipalService agentPrincipals;
    private final ConfigService configService;
    private final ApiRequestTemplateService apiRequestTemplates;
    public ChatModelResolutionService(AgentPrincipalService agentPrincipals,
                                      ConfigService configService,
                                      ApiRequestTemplateService apiRequestTemplates) {
        this.agentPrincipals = agentPrincipals;
        this.configService = configService;
        this.apiRequestTemplates = apiRequestTemplates;
    }
    public Resolution resolve(Session session, String primaryAgentPrincipalId) {
        Resolution resolved = resolveOrNull(session, primaryAgentPrincipalId);
        if (resolved != null) {
            requireTargetConnection(resolved, primaryAgentPrincipalId);
            return resolved;
        }
        throw new CpApiException(HttpStatus.CONFLICT, "LLM_NOT_CONFIGURED",
                "No model resolved: set a default-TO agent default model or an effective model-config profile");
    }
    public Resolution resolveOrNull(Session session, String primaryAgentPrincipalId) {
        if (ApiRequestTemplateService.isModelBindingComplete(session)) {
            return new Resolution(session.getModelProvider(), session.getModelName(),
                    session.getProviderConnectionId(), session.getConnectionRevision(), "session");
        }
        Resolution intent = resolveAgentIntentOrNull(session, primaryAgentPrincipalId);
        if (intent != null) {
            return intent;
        }
        ConfigService.ResolvedLlmProfile profile =
                configService.resolveLlmProfile(UUID.fromString(session.getUserId()),
                        UUID.fromString(session.getWorkspaceId()));
        if (profile != null) {
            return new Resolution(profile.providerId(), profile.model(), profile.providerConnectionId(),
                    profile.connectionRevision(), "llm-profile");
        }
        return null;
    }
    public Resolution resolveForTarget(Session session, String agentPrincipalId) {
        Resolution intent = resolveAgentIntentOrNull(session, agentPrincipalId);
        if (intent != null) {
            requireTargetConnection(intent, agentPrincipalId);
            return intent;
        }
        Resolution fallback = resolveOrNull(session, agentPrincipalId);
        if (fallback != null) {
            requireTargetConnection(fallback, agentPrincipalId);
        }
        return fallback;
    }
    private Resolution resolveAgentIntentOrNull(Session session, String agentPrincipalId) {
        if (agentPrincipalId == null || agentPrincipalId.isBlank()
                || !hasText(session.getWorkspaceId())) {
            return null;
        }
        AgentPrincipalService.DefaultModel intent = null;
        try {
            intent = agentPrincipals.defaultModel(UUID.fromString(agentPrincipalId),
                    UUID.fromString(session.getWorkspaceId()));
        } catch (CpApiException notBound) {
            logger.debug("[LIFECYCLE] service=cp event=model_resolution_principal_skipped "
                    + "principalId={} code={}", agentPrincipalId, notBound.getCode());
        }
        if (intent != null && hasText(intent.provider()) && hasText(intent.model())) {
            List<ProviderConnection> candidates = apiRequestTemplates.effectiveConnections(
                    session.getUserId(), session.getWorkspaceId(), intent.provider().trim());
            ProviderConnection connection = candidates != null && candidates.size() == 1
                    ? candidates.getFirst() : null;
            String source = connection != null
                    ? "agent-principal"
                    : candidates == null || candidates.isEmpty()
                            ? "agent-principal-no-connection"
                            : "agent-principal-ambiguous";
            return new Resolution(intent.provider().trim(), intent.model().trim(),
                    connection == null ? null : connection.getId().toString(),
                    connection == null ? null : connection.getRevision(), source);
        }
        return null;
    }
    private void requireTargetConnection(Resolution resolved, String agentPrincipalId) {
        if (hasText(resolved.providerConnectionId())) {
            return;
        }
        boolean missing = "agent-principal-no-connection".equals(resolved.source());
        boolean ambiguous = "agent-principal-ambiguous".equals(resolved.source());
        if (!missing && !ambiguous) {
            return;
        }
        String target = targetLabel(agentPrincipalId);
        if (ambiguous) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "PROVIDER_CONNECTION_AMBIGUOUS",
                    "TO target " + target + " matches multiple usable chat connections for provider '"
                            + resolved.provider() + "'; select one connection before sending");
        }
        throw new CpApiException(HttpStatus.BAD_REQUEST, "PROVIDER_REQUIRED",
                "TO target " + target + " has no usable chat connection for provider '"
                        + resolved.provider()
                        + "'; add or verify a connection for that Agent before sending");
    }
    private String targetLabel(String agentPrincipalId) {
        if (!hasText(agentPrincipalId)) {
            return "unknown";
        }
        String name = agentPrincipals.readPrincipalName(agentPrincipalId);
        if (hasText(name)) {
            return "'" + name.trim() + "' (" + agentPrincipalId + ")";
        }
        return agentPrincipalId;
    }
    private static CpApiException rebindRequired(String message) {
        return new CpApiException(HttpStatus.CONFLICT, "API_TYPE_REBIND_REQUIRED", message)
                .withExtra(java.util.Map.of("reason", "partial_binding"));
    }
    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
