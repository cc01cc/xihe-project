package com.cc01cc.p.xihe.cp.config;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ConfigKeyRegistry implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(ConfigKeyRegistry.class);
    private static final Set<String> TYPES = Set.of(
            "string", "int", "number", "bool", "enum", "json", "array", "secret-ref");
    private static final Set<String> LAYERS = Set.of(
            "instance", "user", "workspace", "workspace-default");
    private static final Map<String, String> DECLARED_ONLY_KEYS = Map.of(
            "mcp.toolAllowlist", "MCP tool allowlist is declared before the MCP config domain exists");
    private static volatile ConfigKeyRegistry current;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ConfigKeyValueValidator valueValidator;
    private Map<String, KeyDecl> byKey = Map.of();
    private Map<String, List<KeyDecl>> byDomain = Map.of();
    private Map<String, Map<String, String>> defaultsByDomain = Map.of();
    private volatile boolean loaded;
    public ConfigKeyRegistry(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.valueValidator = new ConfigKeyValueValidator(this, objectMapper);
        current = this;
    }
    public record Constraint(BigDecimal min, BigDecimal max, List<String> enumValues, String pattern,
                             List<String> allowlist, String locked, String mode, String unit) {}
    public record KeyDecl(String key, String topLevelKey, String type, JsonNode defaultValue, Constraint constraint,
                          Set<String> layers, boolean lockable, boolean explicitOnly,
                          boolean sessionSurface, boolean sessionOverridable) {
        public String domain() {
            int dot = key.indexOf('.');
            return dot < 0 ? key : key.substring(0, dot);
        }
    }
    @Override
    public void run(ApplicationArguments args) {
        load();
    }
    public synchronized void load() {
        if (loaded) {
            return;
        }
        List<String> constraintProblems = new ArrayList<>();
        List<KeyDecl> rows = jdbc.query(
                "SELECT \"key\", \"type\", \"default\"::text, \"constraint\"::text, layers, lockable, explicit_only, "
                        + "session_surface, session_overridable "
                        + "FROM config_keys ORDER BY \"key\"",
                (rs, index) -> {
                    String key = rs.getString(1);
                    String type = rs.getString(2);
                    String defaultText = rs.getString(3);
                    String constraintText = rs.getString(4);
                    Object[] rawLayers = (Object[]) rs.getArray(5).getArray();
                    String[] layers = Arrays.stream(rawLayers)
                            .map(String.class::cast)
                            .toArray(String[]::new);
                    String domain = key.substring(0, key.indexOf('.'));
                    String leaf = key.substring(domain.length() + 1);
                    String topLevel = leaf;
                    return new KeyDecl(key, topLevel, type,
                            defaultText == null ? null
                                    : ConfigKeySchemaSupport.readJson(defaultText, key + ".default", objectMapper),
                            parseConstraint(constraintText, key, constraintProblems),
                            Set.copyOf(List.of(layers)),
                            rs.getBoolean(6), rs.getBoolean(7), rs.getBoolean(8), rs.getBoolean(9));
                });
        for (int index = 0; index < rows.size(); index++) {
            rows.set(index, ConfigKeySchemaSupport.withResolvedTopLevel(rows, rows.get(index)));
        }
        validate(rows, constraintProblems);
        constraintProblems.addAll(ConfigMatrix.validate(rows));
        if (!constraintProblems.isEmpty()) {
            throw new IllegalStateException("config_keys validation failed:\n- "
                    + String.join("\n- ", constraintProblems));
        }
        Map<String, KeyDecl> keyed = new LinkedHashMap<>();
        Map<String, List<KeyDecl>> grouped = new LinkedHashMap<>();
        for (KeyDecl row : rows) {
            keyed.put(row.key(), row);
            grouped.computeIfAbsent(row.domain(), ignored -> new ArrayList<>()).add(row);
        }
        Map<String, Map<String, String>> defaults = new LinkedHashMap<>();
        grouped.forEach((domain, declarations) -> defaults.put(domain,
                ConfigKeySchemaSupport.assembleDefaults(domain, declarations, objectMapper)));
        this.byKey = Map.copyOf(keyed);
        Map<String, List<KeyDecl>> immutable = new LinkedHashMap<>();
        grouped.forEach((domain, declarations) -> immutable.put(domain, List.copyOf(declarations)));
        this.byDomain = Map.copyOf(immutable);
        this.defaultsByDomain = Map.copyOf(defaults);
        this.loaded = true;
        log.info("Loaded {} config key declarations across {} domains", rows.size(), grouped.size());
    }
    public static ConfigKeyRegistry current() {
        ConfigKeyRegistry registry = current;
        if (registry == null) {
            throw new IllegalStateException(
                    "ConfigKeyRegistry bean has not been constructed; config policy cannot be evaluated");
        }
        return registry;
    }
    private ConfigKeyRegistry loaded() {
        if (!loaded) {
            load();
        }
        return this;
    }
    public KeyDecl declaration(String domain, String topLevelKey) {
        loaded();
        return byKey.get(domain + "." + topLevelKey);
    }
    public List<KeyDecl> rows(String domain) {
        loaded();
        return byDomain.getOrDefault(domain, List.of());
    }
    public List<KeyDecl> all() {
        loaded();
        return List.copyOf(byKey.values());
    }
    public boolean isDeclared(String domain, String topLevelKey) {
        return declaration(domain, topLevelKey) != null;
    }
    public Set<String> topLevelKeys(String domain) {
        Set<String> keys = new TreeSet<>();
        rows(domain).forEach(row -> keys.add(row.topLevelKey()));
        return keys;
    }
    public Map<String, String> defaults(String domain) {
        loaded();
        return defaultsByDomain.getOrDefault(domain, Map.of());
    }
    public String defaultFor(String domain, String topLevelKey) {
        return defaults(domain).get(topLevelKey);
    }
    public Map<String, String> mergeDefaults(String domain, Map<String, String> resolved) {
        if (resolved == null) {
            return null;
        }
        Map<String, String> merged = new LinkedHashMap<>(resolved);
        applyDefaults(domain, merged);
        return merged;
    }
    public void applyDefaults(String domain, Map<String, String> merged) {
        defaults(domain).forEach((key, value) -> {
            String current = merged.get(key);
            if (current == null || current.isBlank()) {
                merged.put(key, value);
            }
        });
    }
    public Set<String> layers(String domain, String topLevelKey) {
        Set<String> layers = new LinkedHashSet<>();
        for (KeyDecl row : rows(domain)) {
            if (row.topLevelKey().equals(topLevelKey)) {
                layers.addAll(row.layers());
            }
        }
        return layers;
    }
    public boolean keyWritable(String layer, String domain, String topLevelKey) {
        return layers(domain, topLevelKey).contains(layer);
    }
    public boolean domainWritable(String layer, String domain) {
        for (KeyDecl row : rows(domain)) {
            if (ConfigPolicy.MODEL_CONFIG_DOMAIN.equals(domain)
                    && ConfigPolicy.TEMPLATE_KEYS.contains(row.topLevelKey())) {
                continue;
            }
            if (row.layers().contains(layer)) {
                return true;
            }
        }
        return false;
    }
    public boolean domainReadable(String layer, String domain) {
        return rows(domain).stream().anyMatch(row -> row.layers().contains(layer));
    }
    public boolean canWrite(String layer, String domain, Map<String, String> entries) {
        if (!LAYERS.contains(layer)) {
            return false;
        }
        if (entries == null || entries.isEmpty()) {
            return domainWritable(layer, domain);
        }
        for (String key : entries.keySet()) {
            if (!keyWritable(layer, domain, key)) {
                return false;
            }
        }
        return true;
    }
    public boolean isInstanceOnlyKey(String domain, String topLevelKey) {
        Set<String> layers = layers(domain, topLevelKey);
        return !layers.isEmpty() && layers.equals(Set.of("instance"));
    }
    public Set<String> instanceOnlyKeys(String domain) {
        Set<String> keys = new TreeSet<>();
        topLevelKeys(domain).forEach(key -> {
            if (isInstanceOnlyKey(domain, key)) {
                keys.add(key);
            }
        });
        return keys;
    }
    public boolean isInstanceOnlyDomain(String domain) {
        Set<String> keys = topLevelKeys(domain);
        return !keys.isEmpty() && keys.stream().allMatch(key -> isInstanceOnlyKey(domain, key));
    }
    public boolean isExplicitOnlyKey(String domain, String topLevelKey) {
        KeyDecl row = declaration(domain, topLevelKey);
        return row != null && row.explicitOnly();
    }
    public boolean isExplicitOnlyDomain(String domain) {
        Set<String> keys = topLevelKeys(domain);
        return !keys.isEmpty() && keys.stream().allMatch(key -> isExplicitOnlyKey(domain, key));
    }
    public boolean isReadableByNonAdmin(String domain) {
        return rows(domain).stream().anyMatch(row -> row.layers().contains("user")
                || row.layers().contains("workspace")
                || row.layers().contains("workspace-default"));
    }
    public boolean isAdminLockApplicable(String domain) {
        return rows(domain).stream().anyMatch(KeyDecl::lockable);
    }
    public boolean hasNonInstanceLayer(String domain, String topLevelKey) {
        return layers(domain, topLevelKey).stream().anyMatch(layer -> !"instance".equals(layer));
    }
    public boolean isScalar(String domain, String topLevelKey) {
        KeyDecl row = declaration(domain, topLevelKey);
        return row != null && !"json".equals(row.type()) && !"array".equals(row.type());
    }
    public boolean lockable(String domain, String topLevelKey) {
        KeyDecl row = declaration(domain, topLevelKey);
        return row != null && row.lockable();
    }
    public boolean sessionSurface(String domain, String topLevelKey) {
        KeyDecl row = declaration(domain, topLevelKey);
        return row != null && row.sessionSurface();
    }
    public boolean sessionOverridable(String domain, String topLevelKey) {
        KeyDecl row = declaration(domain, topLevelKey);
        return row != null && row.sessionOverridable();
    }
    ConfigMatrix.KeyClass matrixClass(String domain, String topLevelKey) {
        KeyDecl row = declaration(domain, topLevelKey);
        if (row == null) {
            return null;
        }
        return ConfigMatrix.classify(row, layers(domain, topLevelKey));
    }
    public String blockedClearReason(String domain, String topLevelKey) {
        for (KeyDecl row : rows(domain)) {
            if (row.topLevelKey().equals(topLevelKey) && row.constraint().locked() != null) {
                return row.constraint().locked();
            }
        }
        return null;
    }
    public List<String> validateEntries(String domain, Map<String, String> entries) {
        return valueValidator.validateEntries(domain, entries);
    }
    private void validate(List<KeyDecl> rows, List<String> constraintProblems) {
        if (rows.isEmpty()) {
            throw new IllegalStateException("config_keys is empty; DEV-017 §2 declaration table is required");
        }
        List<String> problems = new ArrayList<>(constraintProblems);
        Set<String> seen = new LinkedHashSet<>();
        for (KeyDecl row : rows) {
            if (!seen.add(row.key())) {
                problems.add(row.key() + ": duplicate declaration");
            }
            if (!TYPES.contains(row.type())) {
                problems.add(row.key() + ": unknown type " + row.type());
            }
            if (row.layers().isEmpty() || !LAYERS.containsAll(row.layers())) {
                problems.add(row.key() + ": layers must be a non-empty subset of " + LAYERS);
            }
            if (row.constraint() == null) {
                problems.add(row.key() + ": constraint is required (may be empty)");
            } else {
                ConfigKeySchemaSupport.validateConstraint(row, problems);
            }
            String domain = row.domain();
            if (!ConfigPolicy.DOMAINS.contains(domain) && !DECLARED_ONLY_KEYS.containsKey(row.key())) {
                problems.add(row.key() + ": unknown config domain " + domain);
            }
        }
        for (String required : List.of(
                "model-config.defaults.softThresholdPct",
                "agent-config.defaultParticipants",
                "mcp.toolAllowlist")) {
            KeyDecl row = rows.stream().filter(candidate -> candidate.key().equals(required))
                    .findFirst().orElse(null);
            if (row == null) {
                problems.add(required + ": required declaration is missing");
            } else if (row.defaultValue() == null) {
                problems.add(required + ": required declaration has no default");
            }
        }
    }
    private Constraint parseConstraint(String text, String key, List<String> problems) {
        return valueValidator.parse(text, key, problems);
    }
    private Map<String, String> assembleDefaults(String domain, List<KeyDecl> declarations) {
        return ConfigKeySchemaSupport.assembleDefaults(domain, declarations, objectMapper);
    }
}
