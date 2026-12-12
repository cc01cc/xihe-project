package com.cc01cc.p.xihe.cp.principal.service;

import com.cc01cc.p.xihe.cp.policy.CapResolver;
import tools.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;
import java.util.UUID;

@Component
public class AgentPrincipalCapResolver implements CapResolver {
    private final AgentPrincipalService principals;
    public AgentPrincipalCapResolver(AgentPrincipalService principals) {
        this.principals = principals;
    }
    @Override
    public JsonNode resolveCapFor(UUID principalId, UUID workspaceId) {
        return principals.resolveCapFor(principalId, workspaceId);
    }
}
