package com.cc01cc.p.xihe.cp.policy.condition;

import java.util.Map;

public record ConditionContext(Map<String, String> fields) {
    public static final ConditionContext EMPTY = new ConditionContext(Map.of());
    public ConditionContext {
        fields = Map.copyOf(fields == null ? Map.of() : fields);
    }
    public static ConditionContext of(String workspaceId, String sessionId) {
        Map<String, String> fields = new java.util.HashMap<>();
        if (workspaceId != null && !workspaceId.isBlank()) {
            fields.put(ConditionKeys.WORKSPACE, workspaceId);
        }
        if (sessionId != null && !sessionId.isBlank()) {
            fields.put(ConditionKeys.SESSION, sessionId);
        }
        return new ConditionContext(fields);
    }
    public boolean has(String key) {
        if (key == null) {
            return false;
        }
        String value = fields.get(key);
        return value != null && !value.isBlank();
    }
}
