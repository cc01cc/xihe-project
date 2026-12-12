package com.cc01cc.p.xihe.cp.policy;

import java.util.Objects;

public record PolicyRule(
        String actionClass,
        String resource,
        PolicyEffect effect,
        int priority,
        boolean locked,
        long seq) {
    public PolicyRule {
        Objects.requireNonNull(actionClass, "actionClass");
        Objects.requireNonNull(resource, "resource");
        Objects.requireNonNull(effect, "effect");
        if (locked && effect == PolicyEffect.ALLOW) {
            throw new IllegalArgumentException("locked rules may only be DENY or ASK");
        }
    }
    public static PolicyRule of(String actionClass, String resource, PolicyEffect effect) {
        return new PolicyRule(actionClass, resource, effect, 0, false, 0L);
    }
    public static PolicyRule of(String actionClass, String resource, PolicyEffect effect, int priority, long seq) {
        return new PolicyRule(actionClass, resource, effect, priority, false, seq);
    }
    public int specificity() {
        if (!resource.contains("*")) {
            return 2;
        }
        if (resource.endsWith("*") && resource.indexOf('*') == resource.length() - 1) {
            return 1;
        }
        return 0;
    }
}
