package com.cc01cc.p.xihe.cp.config;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

public final class OrgUnitNameKeys {
    public static final String DEFAULT_LOCALE = "zh-CN";
    public static final String EN_LOCALE = "en-US";
    public static final String SEED_ROOT = "orgUnit.seedRoot";
    public static final String SEED_LEADERS = "orgUnit.seedLeaders";
    public static final String SEED_EXECUTION = "orgUnit.seedExecution";
    public static final String SEED_CENTRAL = "orgUnit.seedCentral";
    private static final Map<String, Map<String, String>> LABELS = build();
    private OrgUnitNameKeys() {
    }
    public static String label(String nameKey, String name, String locale) {
        if (nameKey == null || nameKey.isBlank()) {
            return name;
        }
        Map<String, String> byLocale = LABELS.get(nameKey);
        if (byLocale == null) {
            return name;
        }
        String resolved = normalize(locale);
        String translated = byLocale.getOrDefault(resolved, byLocale.get(DEFAULT_LOCALE));
        return translated == null ? name : translated;
    }
    public static String normalize(String locale) {
        if (locale == null || locale.isBlank()) {
            return DEFAULT_LOCALE;
        }
        return locale.trim().toLowerCase(Locale.ROOT).startsWith("en") ? EN_LOCALE : DEFAULT_LOCALE;
    }
    private static Map<String, Map<String, String>> build() {
        Map<String, Map<String, String>> labels = new LinkedHashMap<>();
        put(labels, SEED_ROOT, "默认组织", "Default organization");
        put(labels, SEED_CENTRAL, "中枢组", "Central group");
        put(labels, SEED_LEADERS, "负责人组", "Leads");
        put(labels, SEED_EXECUTION, "执行组", "Execution");
        return labels;
    }
    private static void put(Map<String, Map<String, String>> labels, String key,
                            String zh, String en) {
        labels.put(key, Map.of(DEFAULT_LOCALE, zh, EN_LOCALE, en));
    }
}
