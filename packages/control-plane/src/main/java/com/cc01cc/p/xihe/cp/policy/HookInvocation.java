package com.cc01cc.p.xihe.cp.policy;

import tools.jackson.databind.JsonNode;
import java.util.UUID;

public record HookInvocation(String actionClass, JsonNode payload,
                             UUID sessionId, UUID runId, UUID participantId, UUID workspaceId) {
}
