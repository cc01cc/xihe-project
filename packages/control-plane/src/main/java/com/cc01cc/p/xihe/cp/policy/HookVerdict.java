package com.cc01cc.p.xihe.cp.policy;

import java.util.Locale;
import java.util.Set;

public record HookVerdict(String decision, String reason) {
    public static final String ALLOW = "allow";
    public static final String ASK = "ask";
    public static final String DENY = "deny";
    private static final Set<String> DECISIONS = Set.of(ALLOW, ASK, DENY);
    public HookVerdict {
        if (decision == null || !DECISIONS.contains(decision.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("decision must be one of allow|ask|deny (got: " + decision + ")");
        }
        decision = decision.toLowerCase(Locale.ROOT);
        if (reason == null) {
            reason = "";
        }
    }
    public static HookVerdict allow(String reason) {
        return new HookVerdict(ALLOW, reason);
    }
    public static HookVerdict ask(String reason) {
        return new HookVerdict(ASK, reason);
    }
    public static HookVerdict deny(String reason) {
        return new HookVerdict(DENY, reason);
    }
}
