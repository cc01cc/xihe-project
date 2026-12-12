package com.cc01cc.p.xihe.cp.config;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class ConfigPolicy {
    public static final String MODEL_CONFIG_DOMAIN = "model-config";
    public static final String AGENT_CONFIG_DOMAIN = "agent-config";
    public static final Set<String> TEMPLATE_KEYS =
        Set.of("templates", "connectionDefaultTemplates", "providerModelBindings");
    public static final Set<String> DOMAINS = Set.of(
        "model-config", "embedding", "rag",
        "agent-config", "agent-profile", "user-preference", "logging",
        "approval-policy", "context-templates", "pricing", "job-policy",
        "multiuser-policy", "provider-egress");
    public static final Set<String> UI_DOMAINS = Set.of(
        "model-config", "embedding", "rag", "agent-config",
        "agent-profile", "user-preference", "logging", "approval-policy", "job-policy",
        "provider-egress");
    static final Set<String> INSTANCE_DEDICATED_DOMAINS = Set.of(
        "model-config", "embedding", "context-templates", "pricing");
    private ConfigPolicy() {}
    public static boolean isExplicitOnlyDomain(String domain) {
        return ConfigKeyRegistry.current().isExplicitOnlyDomain(domain);
    }
    public static boolean isExplicitOnlyKey(String domain, String key) {
        return ConfigKeyRegistry.current().isExplicitOnlyKey(domain, key);
    }
    static boolean isEffectiveKey(String domain, String key) {
        ConfigKeyRegistry registry = ConfigKeyRegistry.current();
        return registry.topLevelKeys(domain).contains(key)
                && !registry.isExplicitOnlyKey(domain, key);
    }
    public static boolean isTemplateOnlyWrite(String domain, Map<String, String> entries) {
        return MODEL_CONFIG_DOMAIN.equals(domain) && !entries.isEmpty()
            && TEMPLATE_KEYS.containsAll(entries.keySet());
    }
    public static boolean allowsTemplateOnlyWrite(String layer, String domain, Map<String, String> entries) {
        return ConfigKeyRegistry.current().canWrite(layer, domain, entries);
    }
    public static boolean isLayerWritable(String layer, String domain) {
        return ConfigKeyRegistry.current().domainWritable(layer, domain);
    }
    public static boolean isInstanceOnlyKey(String domain, String key) {
        return ConfigKeyRegistry.current().isInstanceOnlyKey(domain, key);
    }
    public static boolean isReadableByNonAdmin(String domain) {
        return ConfigKeyRegistry.current().isReadableByNonAdmin(domain);
    }
    static boolean isInstanceOnlyDomain(String domain) {
        return ConfigKeyRegistry.current().isInstanceOnlyDomain(domain);
    }
    static boolean isInstanceDedicatedDomain(String domain) {
        return INSTANCE_DEDICATED_DOMAINS.contains(domain);
    }
    static boolean isUserWritableDomain(String domain) {
        return ConfigKeyRegistry.current().domainWritable("user", domain);
    }
    static boolean isWorkspaceWritableDomain(String domain) {
        return ConfigKeyRegistry.current().domainWritable("workspace", domain);
    }
    static boolean isWorkspaceDefaultWritableDomain(String domain) {
        return ConfigKeyRegistry.current().domainWritable("workspace-default", domain);
    }
    static boolean isAdminLockApplicable(String domain) {
        return ConfigKeyRegistry.current().isAdminLockApplicable(domain);
    }
    static Set<String> instanceOnlyKeys(String domain) {
        return ConfigKeyRegistry.current().instanceOnlyKeys(domain);
    }
    static Map<String, String> codeDefaults(String domain) {
        return ConfigKeyRegistry.current().defaults(domain);
    }
    static String blockedClearReason(String domain, String key) {
        return ConfigKeyRegistry.current().blockedClearReason(domain, key);
    }
    static Map<String, String> mergeReadFaceDefaults(String domain, Map<String, String> resolved) {
        return ConfigKeyRegistry.current().mergeDefaults(domain, resolved);
    }
    static Map<String, String> withReadFaceDefaults(String domain, Map<String, String> execution) {
        return ConfigKeyRegistry.current().mergeDefaults(domain, execution);
    }
    static void applyDefaults(String domain, Map<String, String> execution) {
        ConfigKeyRegistry.current().applyDefaults(domain, execution);
    }
    static boolean isProviderSecretKey(String key) {
        String normalized = key.toLowerCase(Locale.ROOT);
        if (normalized.contains("apikey")
                || normalized.contains("secret")
                || normalized.contains("password")) {
            return true;
        }
        if (normalized.contains("maxtoken")) {
            return false;
        }
        return normalized.contains("token");
    }
}
