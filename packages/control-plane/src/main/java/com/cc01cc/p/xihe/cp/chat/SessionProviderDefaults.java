package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;

@Service
public class SessionProviderDefaults {
    public record Defaults(String modelProvider, String modelName, String providerConnectionId,
                           String source) {}
    private final AgentPrincipalService agentPrincipalService;
    private final ConfigService configService;
    public SessionProviderDefaults(AgentPrincipalService agentPrincipalService,
                                   ConfigService configService) {
        this.agentPrincipalService = agentPrincipalService;
        this.configService = configService;
    }
    @Transactional(readOnly = true)
    public Defaults resolve(String userId, String workspaceId, String agentPrincipalId) {
        Defaults resolved = resolveOrNull(userId, workspaceId, agentPrincipalId);
        if (resolved != null) {
            return resolved;
        }
        throw new CpApiException(HttpStatus.BAD_REQUEST, "PROVIDER_REQUIRED",
                "No provider binding: set an agent default model or an effective model-config profile"
                        + " before binding a session");
    }
    @Transactional(readOnly = true)
    public Defaults resolveOrNull(String userId, String workspaceId, String agentPrincipalId) {
        AgentPrincipalService.DefaultModel agentDefault = hasText(workspaceId) && hasText(agentPrincipalId)
                ? agentPrincipalService.defaultModel(
                        requireUuid(agentPrincipalId, "agentPrincipalId"),
                        requireUuid(workspaceId, "workspaceId"))
                : null;
        if (agentDefault != null && hasText(agentDefault.provider()) && hasText(agentDefault.model())) {
            return new Defaults(agentDefault.provider().trim(), agentDefault.model().trim(), null,
                    "agent-principal");
        }
        ConfigService.ResolvedLlmProfile profile =
                configService.resolveLlmProfile(optionalUuid(userId), optionalUuid(workspaceId));
        if (profile != null) {
            return new Defaults(profile.providerId(), profile.model(), profile.providerConnectionId(),
                    "llm-profile");
        }
        return null;
    }
    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
    private static UUID requireUuid(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    field + " is required");
        }
        return parse(value);
    }
    private static UUID optionalUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return parse(value);
    }
    private static UUID parse(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Malformed id: " + value);
        }
    }
}
