package com.cc01cc.p.xihe.cp.config;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Domain constants plus thin policy delegates over {@link ConfigKeyRegistry}.
 *
 * <p>DEV-017 §2 moved defaults, layer sets, lockability, explicit-only and whole-row-clear rules
 * into the {@code config_keys} declaration table. This class keeps the public method names the
 * controller and validators already use, but it no longer owns a second copy of any of those
 * tables.</p>
 */
public final class ConfigPolicy {

    /** task-1411 批 B：并域后的两个合并域。 */
    public static final String MODEL_CONFIG_DOMAIN = "model-config";
    public static final String AGENT_CONFIG_DOMAIN = "agent-config";

    /** `model-config` 里仍由 {@code ApiRequestTemplateService} 承接的三个键。 */
    public static final Set<String> TEMPLATE_KEYS =
        Set.of("templates", "connectionDefaultTemplates", "providerModelBindings");

    /**
     * Agent template lists are read from one explicit layer by AgentTemplateService.
     * They have no merged value: a list from one layer must not replace or inherit
     * another layer's list.
     */
    private static final Set<String> AGENT_TEMPLATE_KEYS = Set.of("presets", "templates");

    public static final Set<String> DOMAINS = Set.of(
        "model-config", "embedding", "rag",
        "agent-config", "agent-profile", "user-preference", "logging",
        "approval-policy", "context-templates", "pricing", "job-policy",
        "multiuser-policy");

    /** PLAN-0554: the 9 domains exposed by the settings UI. */
    public static final Set<String> UI_DOMAINS = Set.of(
        "model-config", "embedding", "rag", "agent-config",
        "agent-profile", "user-preference", "logging", "approval-policy", "job-policy");

    /** Whole-unit domains edited by dedicated panels, not the generic Instance rows. */
    static final Set<String> INSTANCE_DEDICATED_DOMAINS = Set.of(
        "model-config", "embedding", "context-templates", "pricing");

    private ConfigPolicy() {}

    /** A domain is explicit-only when every declared key of that domain is explicit-only. */
    public static boolean isExplicitOnlyDomain(String domain) {
        return ConfigKeyRegistry.current().isExplicitOnlyDomain(domain);
    }

    /** task-1411 批 A：来源算法是键级的。 */
    public static boolean isExplicitOnlyKey(String domain, String key) {
        return ConfigKeyRegistry.current().isExplicitOnlyKey(domain, key);
    }

    /**
     * Whether one declared key participates in the merged effective view.
     *
     * <p>Explicit-only keys are deliberately excluded: their value is meaningful only
     * in the layer that owns it. Agent template lists follow the same rule even though
     * they are multi-layer data, because {@code AgentTemplateService} resolves exactly
     * one layer and never merges template lists.</p>
     */
    static boolean isEffectiveKey(String domain, String key) {
        ConfigKeyRegistry registry = ConfigKeyRegistry.current();
        if (!registry.topLevelKeys(domain).contains(key) || registry.isExplicitOnlyKey(domain, key)) {
            return false;
        }
        return !AGENT_CONFIG_DOMAIN.equals(domain) || !AGENT_TEMPLATE_KEYS.contains(key);
    }

    /** task-1411 批 B：`model-config` 的模板三键可写进 workspace 层。 */
    public static boolean isTemplateOnlyWrite(String domain, Map<String, String> entries) {
        return MODEL_CONFIG_DOMAIN.equals(domain) && !entries.isEmpty()
            && TEMPLATE_KEYS.containsAll(entries.keySet());
    }

    /** Key-level write gate; includes the task-1408 workspace-default template key. */
    public static boolean allowsTemplateOnlyWrite(String layer, String domain, Map<String, String> entries) {
        return ConfigKeyRegistry.current().canWrite(layer, domain, entries);
    }

    /** Domain-level writability: model-config template keys are excluded (key-level exception). */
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

    /** Areas whose keys can hold an administrator lock at all. */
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

    /** Defaults now come from the single declaration table; no separate read-face table exists. */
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
        // maxTokens is a generation parameter, not a credential; runMaxTokens is
        // the PLAN-0492 run-budget parameter (same rule).
        if (normalized.contains("maxtoken")) {
            return false;
        }
        return normalized.contains("token");
    }
}
