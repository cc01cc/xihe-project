package com.cc01cc.p.xihe.cp.trigger;

/**
 * task-1913: the explicit "decide on behalf of user:&lt;id&gt;" grant.
 *
 * <p>A grant is a durable, user-owned fact: the user created a {@code DECIDE_ON_BEHALF}
 * subscription for this guard principal on the guard input event, and the subscription is
 * enabled. It is deliberately NOT an organizational position and NOT inherited: a guard that
 * was not named by this exact user has no grant. The record carries the represented user and the
 * subscription id, so every delegated decision can name its basis.</p>
 */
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

    /** Stable basis ref recorded in the decision record for this grant. */
    public String basisRef() {
        return "grant:decide_on_behalf:user:" + onBehalfOfUserId + ":" + subscriptionId;
    }
}
