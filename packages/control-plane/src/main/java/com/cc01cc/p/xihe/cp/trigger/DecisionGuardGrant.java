package com.cc01cc.p.xihe.cp.trigger;

public record DecisionGuardGrant(String onBehalfOfUserId, String subscriptionId,
                                 String workspaceId) {
    public DecisionGuardGrant {
        if (onBehalfOfUserId == null || onBehalfOfUserId.isBlank()) {
            throw new IllegalArgumentException("onBehalfOfUserId is required");
        }
        if (subscriptionId == null || subscriptionId.isBlank()) {
            throw new IllegalArgumentException("subscriptionId is required");
        }
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new IllegalArgumentException("workspaceId is required");
        }
    }
    public String basisRef() {
        return "grant:decide_on_behalf:user:" + onBehalfOfUserId + ":" + subscriptionId;
    }
}
