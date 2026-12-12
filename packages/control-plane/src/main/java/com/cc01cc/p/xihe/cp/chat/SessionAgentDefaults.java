package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class SessionAgentDefaults {
    public static final String DOMAIN = "agent-config";
    public static final String KEY = "defaultAgentPrincipalId";
    private static final Logger logger = LoggerFactory.getLogger(SessionAgentDefaults.class);
    private final ConfigService configService;
    private final AgentPrincipalService agentPrincipalService;
    public SessionAgentDefaults(ConfigService configService, AgentPrincipalService agentPrincipalService) {
        this.configService = configService;
        this.agentPrincipalService = agentPrincipalService;
    }
    @Transactional(readOnly = true)
    public String resolve(String userId, String workspaceId) {
        UUID userUuid = hasText(userId) ? uuid(userId) : null;
        UUID workspaceUuid = hasText(workspaceId) ? uuid(workspaceId) : null;
        for (Candidate candidate : candidates(userUuid, workspaceUuid)) {
            String raw = candidate.value();
            if (!hasText(raw)) {
                continue;
            }
            UUID principalId;
            try {
                principalId = UUID.fromString(raw.trim());
            } catch (IllegalArgumentException e) {
                logger.warn("[task-106] event=default_agent_skipped layer={} reason=invalid_uuid length={}",
                        candidate.layer(), raw.trim().length());
                continue;
            }
            if (!agentPrincipalService.isSessionAgentUsable(workspaceUuid, principalId)) {
                logger.warn("[task-106] event=default_agent_skipped layer={} principalId={} workspaceId={} "
                        + "reason=principal_not_usable", candidate.layer(), principalId, workspaceUuid);
                continue;
            }
            return principalId.toString();
        }
        throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "agentPrincipalId is required: no usable default agent was resolved for this session. "
                        + "Configure " + DOMAIN + "." + KEY + " (workspace > workspace-default > user > "
                        + "instance). A default only counts while the principal is enabled and bound to "
                        + "the workspace.");
    }
    @Transactional(readOnly = true)
    public String resolveOrNull(String userId, String workspaceId) {
        try {
            return resolve(userId, workspaceId);
        } catch (CpApiException noUsableDefault) {
            logger.info("[task-1365] event=session_created_without_agent userId={} workspaceId={}",
                    userId, workspaceId);
            return null;
        }
    }
    private List<Candidate> candidates(UUID userUuid, UUID workspaceUuid) {
        List<Candidate> chain = new ArrayList<>();
        chain.add(new Candidate("env", configService.envOverridden(DOMAIN).get(KEY)));
        if (configService.isAdminLocked(DOMAIN, KEY)) {
            chain.add(new Candidate("instance-lock", configService.instanceValue(DOMAIN, KEY)));
            return chain;
        }
        if (workspaceUuid != null) {
            chain.add(new Candidate("workspace",
                    configService.layerEntries("workspace", DOMAIN, null, workspaceUuid).get(KEY)));
            chain.add(new Candidate("workspace-default",
                    configService.layerEntries("workspace-default", DOMAIN, null, null).get(KEY)));
        }
        if (userUuid != null) {
            chain.add(new Candidate("user",
                    configService.layerEntries("user", DOMAIN, userUuid, null).get(KEY)));
        }
        chain.add(new Candidate("instance", configService.instanceValue(DOMAIN, KEY)));
        return chain;
    }
    private static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Malformed id: " + value);
        }
    }
    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
    private record Candidate(String layer, String value) {}
}
