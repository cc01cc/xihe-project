package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.egress.ProviderEgressConfigReader;

import java.util.Map;

/**
 * Write-time validators whose semantics belong to a feature package, not the seven-column
 * declaration table. Hooks call into this class from {@link ConfigValidator#validateByDeclaration}.
 */
final class CompanionValidator {

    static final String EGRESS_DOMAIN = ProviderEgressConfigReader.DOMAIN;
    static final String EGRESS_ALLOWED_HOSTS = ProviderEgressConfigReader.KEY_ALLOWED_HOSTS;
    static final String EGRESS_ALLOW_LOOPBACK = ProviderEgressConfigReader.KEY_ALLOW_LOOPBACK;
    static final String EGRESS_ALLOW_PRIVATE = ProviderEgressConfigReader.KEY_ALLOW_PRIVATE;

    private CompanionValidator() {}

    /** Returns the first violation, or {@code null}; empty values are an explicit fail-closed state. */
    static String validateEgress(Map<String, String> entries) {
        if (entries == null || !entries.containsKey(EGRESS_ALLOWED_HOSTS)) {
            return null;
        }
        return ProviderEgressConfigReader.validateAllowedHosts(entries.get(EGRESS_ALLOWED_HOSTS));
    }
}
