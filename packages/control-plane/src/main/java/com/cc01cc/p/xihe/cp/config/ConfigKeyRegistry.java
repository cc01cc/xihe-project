package com.cc01cc.p.xihe.cp.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * DEV-017 §2: the single declaration table for every config key.
 *
 * <p>Rows are read from the {@code config_keys} table at startup. The seven columns are exactly
 * {@code key / type / default / constraint / layers / lockable / explicit_only}; no alias column
 * and no compatibility column exists (D-1953). {@link ConfigPolicy} and {@link ConfigService}
 * delegate their old static tables here, so defaults, layer sets, lockability, explicit-only and
 * whole-row-clear rules have one source.</p>
 *
 * <p>Since task-1537 the declaration is also the only <em>validator</em> for {@code type} and
 * {@code constraint}: {@link ConfigValidator} no longer reads {@code config-schemas/*.json} on the
 * write path. Those JSON files stay in the tree as the UI codegen + structure/example source (the
 * settings UI reads them through {@code gen-config-schema.mjs}); they are not a second validator.</p>
 *
 * <p>The static accessor exists because the read/write gates are static today. The instance is
 * installed in the constructor, so {@link #current()} works for any bean that is constructed after
 * this one; the row load is lazy (first data access) and is also forced eagerly by
 * {@link #run(ApplicationArguments)} so a malformed table still aborts startup. Ordered so the eager
 * load happens before other runners.</p>
 */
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
        // task-1537 item 5: usable right after construction; the previous ApplicationRunner-only
        // install made every bean-init call a landmine.
        current = this;
    }

    /** One constraint value. Absent members stay null; they are omitted from the wire shape. */
    public record Constraint(BigDecimal min, BigDecimal max, List<String> enumValues, String pattern,
                             List<String> allowlist, String locked, String mode, String unit) {}

    /** One {@code config_keys} row. */
    public record KeyDecl(String key, String topLevelKey, String type, JsonNode defaultValue, Constraint constraint,
                          Set<String> layers, boolean lockable, boolean explicitOnly) {
        public String domain() {
            int dot = key.indexOf('.');
            return dot < 0 ? key : key.substring(0, dot);
        }
    }

    /**
     * Runs after Flyway has migrated the datasource, before the application reports ready. A
     * validation failure aborts startup and prints every offending key.
     */
    @Override
    public void run(ApplicationArguments args) {
        load();
    }

    /** Idempotent: the runner forces it eagerly, data access falls back to it lazily. */
    public synchronized void load() {
        if (loaded) {
            return;
        }
        List<String> constraintProblems = new ArrayList<>();
        List<KeyDecl> rows = jdbc.query(
                "SELECT \"key\", \"type\", \"default\"::text, \"constraint\"::text, layers, lockable, explicit_only "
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
                    // Resolved after the full row set is known (see installTopLevelKeys): the
                    // longest declared prefix is the top-level key, which keeps dotted real keys
                    // such as user-preference.layout.global distinct from nested model-config.defaults.*.
                    String topLevel = leaf;
                    return new KeyDecl(key, topLevel, type,
                            defaultText == null ? null : readJson(defaultText, key + ".default"),
                            parseConstraint(constraintText, key, constraintProblems),
                            Set.copyOf(List.of(layers)),
                            rs.getBoolean(6), rs.getBoolean(7));
                });
        for (int index = 0; index < rows.size(); index++) {
            rows.set(index, withResolvedTopLevel(rows, rows.get(index)));
        }
        validate(rows, constraintProblems);

        Map<String, KeyDecl> keyed = new LinkedHashMap<>();
        Map<String, List<KeyDecl>> grouped = new LinkedHashMap<>();
        for (KeyDecl row : rows) {
            keyed.put(row.key(), row);
            grouped.computeIfAbsent(row.domain(), ignored -> new ArrayList<>()).add(row);
        }
        Map<String, Map<String, String>> defaults = new LinkedHashMap<>();
        grouped.forEach((domain, declarations) -> defaults.put(domain, assembleDefaults(domain, declarations)));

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

    /** Reads the declaration table on first use, so callers never observe an unloaded registry. */
    private ConfigKeyRegistry loaded() {
        if (!loaded) {
            load();
        }
        return this;
    }

    /**
     * task-1537 item 1: the top-level storage key is derived from the declaration table itself, so
     * {@code config-schemas/*.json} is not consulted. The shortest declared strict prefix wins
     * ({@code model-config.defaults.softThresholdPct} → {@code defaults}); a dotted key with no
     * declared ancestor is stored under its full dotted name
     * ({@code user-preference.layout.global}).
     */
    private KeyDecl withResolvedTopLevel(List<KeyDecl> rows, KeyDecl row) {
        Set<String> declared = new LinkedHashSet<>();
        rows.forEach(candidate -> declared.add(candidate.key()));
        String domain = row.domain();
        String leaf = row.key().substring(domain.length() + 1);
        String topLevel = leaf;
        int dot = leaf.indexOf('.');
        while (dot >= 0) {
            String prefix = leaf.substring(0, dot);
            if (declared.contains(domain + "." + prefix)) {
                topLevel = prefix;
                break;
            }
            dot = leaf.indexOf('.', dot + 1);
        }
        return new KeyDecl(row.key(), topLevel, row.type(), row.defaultValue(), row.constraint(),
                row.layers(), row.lockable(), row.explicitOnly());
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

    /** Top-level keys of one domain (the lock-page candidate set). */
    public Set<String> topLevelKeys(String domain) {
        Set<String> keys = new TreeSet<>();
        rows(domain).forEach(row -> keys.add(row.topLevelKey()));
        return keys;
    }

    /** Defaults for one domain, rendered as the string values the config table stores. */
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

    /** Blank rows mean "cleared", so they do not pin a key away from its declared default. */
    public void applyDefaults(String domain, Map<String, String> merged) {
        defaults(domain).forEach((key, value) -> {
            String current = merged.get(key);
            if (current == null || current.isBlank()) {
                merged.put(key, value);
            }
        });
    }

    /** Layer union for one top-level key (nested declarations contribute to their parent). */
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

    /**
     * Domain-level layer gate. Model-config template keys are a key-level exception (D-1140 /
     * task-1408), so they are excluded here: the domain only counts as writable when a
     * non-template key allows the layer.
     */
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

    /** Read gate: unlike the write gate, a template-only layer is readable. */
    public boolean domainReadable(String layer, String domain) {
        return rows(domain).stream().anyMatch(row -> row.layers().contains(layer));
    }

    public boolean canWrite(String layer, String domain, Map<String, String> entries) {
        if (!LAYERS.contains(layer)) {
            return false;
        }
        // An empty body is a whole-unit clear, so it must satisfy the domain-level gate;
        // treating "no keys" as "every key is writable" would open whole-unit clears on layers
        // that only hold a key-level exception (workspace-default / model-config / templates).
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

    /** {@code constraint.locked=clear} means a whole-row clear is forbidden. */
    public String blockedClearReason(String domain, String topLevelKey) {
        for (KeyDecl row : rows(domain)) {
            if (row.topLevelKey().equals(topLevelKey) && row.constraint().locked() != null) {
                return row.constraint().locked();
            }
        }
        return null;
    }

    /** task-1537 item 1: single-source value validation; see {@link ConfigKeyValueValidator}. */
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
                validateConstraint(row, problems);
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
        if (!problems.isEmpty()) {
            throw new IllegalStateException("config_keys validation failed:\n- " + String.join("\n- ", problems));
        }
    }

    private void validateConstraint(KeyDecl row, List<String> problems) {
        Constraint constraint = row.constraint();
        // task-1537 item 2: mode membership was already rejected in parseConstraint; here we only
        // need cross-field sanity. Every member-type violation is reported there with key + field.
        if (constraint.min() != null && constraint.max() != null
                && constraint.min().compareTo(constraint.max()) > 0) {
            problems.add(row.key() + ": constraint.min is greater than constraint.max");
        }
        if (row.type().equals("enum") && (constraint.enumValues() == null || constraint.enumValues().isEmpty())) {
            problems.add(row.key() + ": enum type requires constraint.enum");
        }
        if (row.type().equals("array") && row.topLevelKey().equals("defaultParticipants")
                && (constraint.max() == null || constraint.max().intValue() != 20)) {
            problems.add(row.key() + ": defaultParticipants constraint.max must be 20");
        }
    }

    /** task-1537 item 2: member-type validation lives in {@link ConfigKeyValueValidator#parse}. */
    private Constraint parseConstraint(String text, String key, List<String> problems) {
        return valueValidator.parse(text, key, problems);
    }

    private Map<String, String> assembleDefaults(String domain, List<KeyDecl> declarations) {
        Map<String, String> flat = new LinkedHashMap<>();
        Map<String, ObjectNode> nested = new LinkedHashMap<>();
        declarations.stream()
                .sorted(Comparator.comparing(KeyDecl::key))
                .forEach(row -> {
                    if (row.defaultValue() == null || row.defaultValue().isNull()) {
                        return;
                    }
                    String leaf = row.key().substring(domain.length() + 1);
                    int dot = leaf.indexOf('.');
                    if (dot < 0) {
                        flat.put(leaf, render(row.defaultValue(), row.type()));
                    } else {
                        String parent = leaf.substring(0, dot);
                        String child = leaf.substring(dot + 1);
                        setPath(nested.computeIfAbsent(parent, ignored -> objectMapper.createObjectNode()),
                                child, row.defaultValue());
                    }
                });
        nested.forEach((key, value) -> flat.put(key, value.toString()));
        return Map.copyOf(flat);
    }

    private void setPath(ObjectNode root, String path, JsonNode value) {
        int dot = path.indexOf('.');
        if (dot < 0) {
            root.set(path, value);
            return;
        }
        String head = path.substring(0, dot);
        JsonNode existing = root.get(head);
        ObjectNode child = existing instanceof ObjectNode object ? object : objectMapper.createObjectNode();
        root.set(head, child);
        setPath(child, path.substring(dot + 1), value);
    }

    private String render(JsonNode value, String type) {
        return switch (type) {
            case "json", "array" -> value.toString();
            case "int" -> value.asLong() + "";
            case "number" -> value.decimalValue().stripTrailingZeros().toPlainString();
            case "bool" -> value.asBoolean() + "";
            default -> value.asText();
        };
    }

    private JsonNode readJson(String text, String key) {
        try {
            return objectMapper.readTree(text);
        } catch (Exception malformed) {
            throw new IllegalStateException(key + ": invalid JSON in config_keys", malformed);
        }
    }
}
