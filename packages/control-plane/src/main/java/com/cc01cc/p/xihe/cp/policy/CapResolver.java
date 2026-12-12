package com.cc01cc.p.xihe.cp.policy;

import tools.jackson.databind.JsonNode;
import java.util.UUID;

@FunctionalInterface
public interface CapResolver {
    JsonNode resolveCapFor(UUID principalId, UUID workspaceId);
}
