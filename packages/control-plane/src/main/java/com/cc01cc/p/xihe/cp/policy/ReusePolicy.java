package com.cc01cc.p.xihe.cp.policy;

import java.util.Locale;
import java.util.Set;

public final class ReusePolicy {
    public enum Tier { ONCE, SESSION, SAVED }
    private static final int RANK_MANUAL = 1;
    private static final int RANK_AUTO = 0;
    private ReusePolicy() {}
    public static Tier tierOf(String decisionKind) {
        if (decisionKind == null) {
            return null;
        }
        return switch (decisionKind) {
            case "once" -> Tier.ONCE;
            case "session" -> Tier.SESSION;
            case "saved" -> Tier.SAVED;
            default -> null;
        };
    }
    public static Set<Tier> allowedTiers(ToolShape shape, String actionClass) {
        if (actionClass != null && PolicyLayer.UNCLASSIFIED_ACTION.equals(actionClass)) {
            return Set.of(Tier.ONCE);
        }
        if (shape == null) {
            return Set.of(Tier.ONCE);
        }
        return switch (shape) {
            case STRUCTURED -> ToolFaceRegistry.ACTION_DELETE.equals(actionClass)
                    ? Set.of(Tier.ONCE)
                    : Set.of(Tier.ONCE, Tier.SESSION, Tier.SAVED);
            case INTERPRETER -> Set.of(Tier.ONCE, Tier.SESSION);
            case OPAQUE -> Set.of(Tier.ONCE);
        };
    }
    public static boolean allows(Tier tier, ToolShape shape, String actionClass) {
        return tier == null || allowedTiers(shape, actionClass).contains(tier);
    }
    public static int modeRank(String mode) {
        if (mode == null || mode.isBlank()) {
            return RANK_MANUAL;
        }
        return switch (mode.toLowerCase(Locale.ROOT)) {
            case "manual" -> RANK_MANUAL;
            case "auto" -> RANK_AUTO;
            default -> RANK_MANUAL;
        };
    }
    public static String normalizeArgumentsHash(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim();
        return normalized.startsWith("sha256:") ? normalized : "sha256:" + normalized;
    }
}
