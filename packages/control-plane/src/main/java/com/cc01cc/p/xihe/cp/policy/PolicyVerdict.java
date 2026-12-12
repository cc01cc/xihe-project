package com.cc01cc.p.xihe.cp.policy;

import java.util.List;

public record PolicyVerdict(
        PolicyEffect effect,
        String matchedRule,
        PolicyLayer sourceLayer,
        String mode,
        String reason,
        String allowedBy,
        List<String> resources) {
    public PolicyVerdict {
        resources = resources == null ? List.of() : List.copyOf(resources);
    }
    public static PolicyVerdict of(PolicyEffect effect, String matchedRule, PolicyLayer layer,
                                   String mode, String reason) {
        return new PolicyVerdict(effect, matchedRule, layer, mode, reason, null, List.of());
    }
    public static PolicyVerdict of(PolicyEffect effect, String matchedRule, PolicyLayer layer,
                                   String mode, String reason, List<String> resources) {
        return new PolicyVerdict(effect, matchedRule, layer, mode, reason, null, resources);
    }
    public PolicyVerdict allowedByMode(String bypassOrigin) {
        return new PolicyVerdict(PolicyEffect.ALLOW, matchedRule, sourceLayer, mode, reason,
                bypassOrigin, resources);
    }
}
