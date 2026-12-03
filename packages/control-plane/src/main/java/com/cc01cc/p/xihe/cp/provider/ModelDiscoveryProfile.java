package com.cc01cc.p.xihe.cp.provider;

import java.util.Arrays;
import java.util.Locale;

/**
 * Model-discovery intent. {@code auto} tries the provider catalogue and falls
 * back to the explicitly configured manual list when discovery is unsupported.
 */
public enum ModelDiscoveryProfile {
    AUTO("auto"),
    REMOTE("remote-models"),
    CURATED("curated"),
    MANUAL("manual");

    private final String wireValue;

    ModelDiscoveryProfile(String wireValue) {
        this.wireValue = wireValue;
    }

    public String wireValue() {
        return wireValue;
    }

    public boolean remoteFirst() {
        return this != MANUAL;
    }

    public boolean usesDiscoveryUrl() {
        return this == AUTO || this == REMOTE;
    }

    public boolean manualFallback() {
        return this == AUTO;
    }

    public static ModelDiscoveryProfile parse(String value) {
        String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return Arrays.stream(values())
                .filter(profile -> profile.wireValue.equals(normalized))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Unsupported model discovery mode"));
    }
}
