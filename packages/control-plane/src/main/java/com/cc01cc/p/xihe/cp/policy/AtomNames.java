package com.cc01cc.p.xihe.cp.policy;

import java.util.Locale;

public final class AtomNames {
    public static final String ACTION_PREFIX = "action:";
    public static final String CAPABILITY_PREFIX = "cap:";
    private AtomNames() {
    }
    public static String action(String actionClass) {
        if (actionClass == null) {
            return null;
        }
        String value = actionClass.trim();
        if (value.isEmpty() || value.startsWith(ACTION_PREFIX) || value.startsWith(CAPABILITY_PREFIX)) {
            return value;
        }
        return ACTION_PREFIX + value;
    }
    public static String capability(String capability) {
        if (capability == null) {
            return null;
        }
        String value = capability.trim();
        if (value.isEmpty() || value.startsWith(CAPABILITY_PREFIX)) {
            return value;
        }
        return CAPABILITY_PREFIX + value;
    }
    public static String bare(String atom) {
        if (atom == null) {
            return null;
        }
        String value = atom.trim();
        if (value.startsWith(ACTION_PREFIX)) {
            return value.substring(ACTION_PREFIX.length());
        }
        if (value.startsWith(CAPABILITY_PREFIX)) {
            return value.substring(CAPABILITY_PREFIX.length());
        }
        return value;
    }
    public static boolean isPrefixed(String atom) {
        if (atom == null) {
            return false;
        }
        String value = atom.trim();
        return value.startsWith(ACTION_PREFIX) || value.startsWith(CAPABILITY_PREFIX);
    }
    public static boolean isCapabilityFamily(String atom) {
        if (atom == null) {
            return false;
        }
        return atom.trim().startsWith(CAPABILITY_PREFIX);
    }
    public static String normalize(String atom) {
        String value = isPrefixed(atom) ? atom.trim() : action(atom);
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }
}
