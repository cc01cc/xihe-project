package com.cc01cc.p.xihe.cp.egress;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Resolves the effective provider egress configuration for one policy evaluation.
 *
 * <p>The DB-backed instance domain is the only source. There is no deployment env overlay: a fresh
 * install seeds the MVP public origins in the migration, and administrators can replace every axis
 * from the instance config API.</p>
 *
 * <p>The read is deliberately not cached: a normal config write must affect the next request in the
 * same JVM. Parsing happens per evaluation so a bad DB edit is treated as an empty, fail-closed
 * value and logged once per content; it cannot crash the request path.</p>
 */
public final class ProviderEgressConfigReader {

    public static final String DOMAIN = "provider-egress";
    public static final String KEY_ALLOWED_HOSTS = "allowedHosts";
    public static final String KEY_ALLOW_LOOPBACK = "allowLoopback";
    public static final String KEY_ALLOW_PRIVATE = "allowPrivate";

    private static final Logger log = LoggerFactory.getLogger(ProviderEgressConfigReader.class);
    private static final int MAX_ALLOWED_HOSTS = 128;
    private static final int MAX_ALLOWED_HOSTS_LENGTH = 4096;

    private final Supplier<Map<String, String>> instanceValues;
    private volatile String lastInvalidSignature;

    ProviderEgressConfigReader(ObjectProvider<ConfigService> configService) {
        this(() -> readInstance(configService));
    }

    /** Test seam: read the instance rows without constructing a Spring ObjectProvider. */
    ProviderEgressConfigReader(Supplier<Map<String, String>> instanceValues) {
        this.instanceValues = instanceValues;
    }

    /** Production entry point: resolve from the current instance config rows. */
    OutboundUrlPolicy.EgressRules current() {
        return current(instanceValues.get());
    }

    /** Test seam: resolve one already-read instance snapshot without touching Spring. */
    OutboundUrlPolicy.EgressRules current(Map<String, String> instance) {
        String allowedHosts = instance.get(KEY_ALLOWED_HOSTS);
        // An explicitly empty value is a fail-closed state, never "fall back to the registry
        // default": the default only seeds the first row (V292). A stored blank that would silently
        // re-expand to every catalog origin defeats the point of an admin being able to close it.
        boolean allowLoopback = parseBoolean(instance.get(KEY_ALLOW_LOOPBACK), false);
        boolean allowPrivate = parseBoolean(instance.get(KEY_ALLOW_PRIVATE), false);
        List<com.cc01cc.p.xihe.cp.egress.EgressEndpointRules.EndpointRule> rules;
        try {
            rules = OutboundUrlPolicy.parseEndpointRulesForConfig(allowedHosts);
        } catch (IllegalArgumentException invalid) {
            String signature = String.valueOf(allowedHosts);
            if (!signature.equals(lastInvalidSignature)) {
                lastInvalidSignature = signature;
                log.warn("[EGRESS] provider-egress.allowedHosts is invalid; failing closed: {}",
                        invalid.getMessage());
            }
            rules = List.of();
        }
        return new OutboundUrlPolicy.EgressRules(
                rules, allowLoopback, allowPrivate, List.of());
    }

    private static Map<String, String> readInstance(ObjectProvider<ConfigService> configService) {
        ConfigService service = configService.getIfAvailable();
        if (service == null) {
            return Map.of();
        }
        try {
            // The seeded value lives in config_keys.default, not as an explicit row, so read the
            // resolved instance view (which applies the declared default) rather than the raw
            // row map. The generic config rule treats a blank row as "cleared" and re-applies the
            // declared default; this domain is the exception: an explicit blank allowlist is an
            // operator decision to close egress and must stay blank (fail-closed).
            Map<String, String> resolved = new java.util.LinkedHashMap<>(
                    service.resolveDomain(DOMAIN, null, null));
            Map<String, String> raw = service.layerEntries("instance", DOMAIN, null, null);
            if (raw.containsKey(KEY_ALLOWED_HOSTS)) {
                resolved.put(KEY_ALLOWED_HOSTS, raw.get(KEY_ALLOWED_HOSTS));
            }
            return resolved;
        } catch (RuntimeException unavailable) {
            log.warn("[EGRESS] provider egress config read failed; failing closed: {}",
                    unavailable.getMessage());
            return Map.of();
        }
    }

    static List<String> splitAllowedHosts(String raw) {
        List<String> entries = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return entries;
        }
        for (String part : raw.split(",")) {
            String entry = part.trim();
            if (!entry.isEmpty()) {
                entries.add(entry);
            }
        }
        return entries;
    }

    public static String validateAllowedHosts(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        List<String> entries = splitAllowedHosts(raw);
        if (entries.size() > MAX_ALLOWED_HOSTS) {
            return KEY_ALLOWED_HOSTS + ": at most " + MAX_ALLOWED_HOSTS + " entries are allowed";
        }
        if (raw.length() > MAX_ALLOWED_HOSTS_LENGTH) {
            return KEY_ALLOWED_HOSTS + ": at most " + MAX_ALLOWED_HOSTS_LENGTH + " characters";
        }
        for (String entry : entries) {
            try {
                OutboundUrlPolicy.parseEndpointRuleForConfig(entry);
            } catch (RuntimeException invalid) {
                return KEY_ALLOWED_HOSTS + ": invalid entry '" + entry + "': "
                        + invalid.getMessage();
            }
        }
        return null;
    }

    private static boolean parseBoolean(String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return "true".equalsIgnoreCase(raw.trim());
    }
}
