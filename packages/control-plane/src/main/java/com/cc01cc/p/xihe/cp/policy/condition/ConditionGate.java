package com.cc01cc.p.xihe.cp.policy.condition;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record ConditionGate(ConditionContext context, Map<String, List<Condition>> byGrantId) {
    private static final ConditionGate NONE = new ConditionGate(ConditionContext.EMPTY, Map.of());
    public ConditionGate {
        context = context == null ? ConditionContext.EMPTY : context;
        Map<String, List<Condition>> copy = new LinkedHashMap<>();
        if (byGrantId != null) {
            byGrantId.forEach((grantId, conditions) -> {
                if (grantId != null && conditions != null && !conditions.isEmpty()) {
                    copy.put(grantId, List.copyOf(conditions));
                }
            });
        }
        byGrantId = Map.copyOf(copy);
    }
    public static ConditionGate none() {
        return NONE;
    }
    public boolean isInert() {
        return byGrantId.isEmpty();
    }
    public List<Condition> forGrant(String grantId) {
        if (grantId == null) {
            return List.of();
        }
        return byGrantId.getOrDefault(grantId, List.of());
    }
    public ConditionBaseline.Result check(String grantId) {
        return ConditionBaseline.check(forGrant(grantId), context);
    }
}
