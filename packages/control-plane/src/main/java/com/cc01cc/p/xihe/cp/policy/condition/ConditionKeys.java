package com.cc01cc.p.xihe.cp.policy.condition;

import java.util.Set;

public final class ConditionKeys {
    public static final String WORKSPACE = "workspace";
    public static final String SESSION = "session";
    private static final Set<String> REGISTERED = Set.of(WORKSPACE, SESSION);
    private ConditionKeys() {
    }
    public static Set<String> registered() {
        return REGISTERED;
    }
    public static boolean isRegistered(String key) {
        return key != null && REGISTERED.contains(key);
    }
}
