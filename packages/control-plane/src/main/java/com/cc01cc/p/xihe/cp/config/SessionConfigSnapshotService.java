package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry.Constraint;
import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry.KeyDecl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * DEV-017 §3: the session's configuration snapshot.
 *
 * <p>At creation the effective values are merged from the database layers
 * ({@code instance → user → workspace-default → workspace}), the declared default is applied when
 * no layer has a value, and the declaration's constraint is applied. The whole document is written
 * to {@code sessions.config_snapshot}; the session read path returns that column and never
 * re-resolves the upper layers (requirement 4: no "recompute on read" compatibility branch).</p>
 *
 * <p>Session edits go through {@link #update(JsonNode, Map, String)}: same constraint application,
 * and a rejected value carries the key, the source layer and the allowed range.</p>
 */
@Service
public class SessionConfigSnapshotService {

    private static final Logger log = LoggerFactory.getLogger(SessionConfigSnapshotService.class);
    private static final String CONTEXT_TEMPLATES = "context-templates";
    private static final Set<String> NON_SCALAR_TYPES = Set.of("json", "array");

    private final ConfigKeyRegistry registry;
    private final ConfigService configService;
    private final ObjectMapper objectMapper;

    public SessionConfigSnapshotService(ConfigKeyRegistry registry, ConfigService configService,
                                        ObjectMapper objectMapper) {
        this.registry = registry;
        this.configService = configService;
        this.objectMapper = objectMapper;
    }

    /** Builds the full snapshot for a new session. */
    public JsonNode compute(String userId, String workspaceId) {
        if (registry.all().isEmpty()) {
            throw new IllegalStateException(
                    "config_keys is not loaded; cannot snapshot the session configuration");
        }
        UUID user = uuidOrNull(userId);
        UUID workspace = uuidOrNull(workspaceId);
        TreeMap<String, String> canonical = new TreeMap<>();
        ObjectNode values = objectMapper.createObjectNode();
        for (String domain : domains()) {
            Map<String, Map<String, String>> layers = layerEntries(domain, user, workspace);
            Map<String, String> merged = mergedDomain(domain, user, workspace, layers);
            for (String topLevel : new TreeSet<>(registry.topLevelKeys(domain))) {
                String value = merged.get(topLevel);
                if (value == null || value.isBlank()) {
                    // DEV-017 §3: no layer and no default ⇒ not written at all.
                    continue;
                }
                String source = sourceLayer(topLevel, layers);
                if (source == null) {
                    String declaredDefault = defaultFor(domain, topLevel);
                    source = declaredDefault != null && declaredDefault.equals(value)
                            ? "default" : "env";
                }
                Clamped clamped = clampTopLevel(domain, topLevel, value, source, true);
                canonical.put(domain + "." + topLevel, clamped.value());
                values.set(domain + "." + topLevel, valueNode(clamped));
            }
        }
        ObjectNode root = objectMapper.createObjectNode();
        root.put("digest", digest(canonical));
        root.put("capturedAt", Instant.now().toString());
        root.set("values", values);
        log.info("[LIFECYCLE] service=cp event=session_config_snapshot keys={}", values.size());
        return root;
    }

    /** Snapshot-only read: the caller must return this document, not a fresh resolve. */
    public JsonNode read(JsonNode snapshot) {
        return snapshot;
    }

    /**
     * Subagent snapshot: the parent's frozen document, never re-merged from the upper layers
     * (task-1520 ruling 3). Called by {@code SpawnSubmissionCoordinator} and
     * {@code DelegationSubmissionCoordinator}; a fork calls {@link #inheritVerbatim} instead.
     *
     * <p>Re-resolving {@code instance → user → workspace} would let a subagent hold a value its
     * parent never had, which is the widening 1522 models as
     * {@code allowed(child) = declared constraint ∧ parent allowed}. Taking the parent document as
     * the only input is the sound half of that rule before {@code session_allowed_config} exists;
     * the narrowing itself (whitelist intersection, permission AND, remaining budget) is 1522's.</p>
     *
     * <p>No {@code v} changes, so the {@code digest} carries over unchanged: same values, same
     * fingerprint. Only {@code src} becomes {@code inherited} (except instance-only keys, which are
     * nobody's to change) and {@code capturedAt}/{@code inheritedFrom} are stamped.</p>
     *
     * @throws IllegalStateException when the parent has no snapshot (a broken V208 invariant)
     */
    public JsonNode deriveForChild(JsonNode parentSnapshot, UUID parentSessionId) {
        requireFrozen(parentSnapshot, parentSessionId);
        ObjectNode root = parentSnapshot.deepCopy();
        JsonNode inherited = root.get("values");
        ObjectNode values = objectMapper.createObjectNode();
        if (inherited.isObject()) {
            inherited.fields().forEachRemaining(entry -> {
                JsonNode node = entry.getValue();
                if (node instanceof ObjectNode object) {
                    ObjectNode copy = object.deepCopy();
                    if (!"instance".equals(copy.path("src").asText())) {
                        copy.put("src", "inherited");
                    }
                    values.set(entry.getKey(), copy);
                } else {
                    values.set(entry.getKey(), node);
                }
            });
        }
        root.set("values", values);
        root.put("capturedAt", Instant.now().toString());
        root.put("inheritedFrom", parentSessionId == null ? "" : parentSessionId.toString());
        return root;
    }

    /**
     * A fork keeps the source document byte-for-byte, including every {@code src} layer name: same
     * owner, same history, branched — not a subagent being narrowed. The copy is independent from
     * then on, so editing the fork never touches the source.
     */
    public JsonNode inheritVerbatim(JsonNode parentSnapshot, UUID parentSessionId) {
        requireFrozen(parentSnapshot, parentSessionId);
        return parentSnapshot.deepCopy();
    }

    private static void requireFrozen(JsonNode parentSnapshot, UUID parentSessionId) {
        if (parentSnapshot == null || !parentSnapshot.isObject() || parentSnapshot.get("values") == null) {
            throw new IllegalStateException(
                    "parent session " + parentSessionId + " has no config_snapshot; a child must"
                            + " inherit one and must not re-resolve the upper layers");
        }
    }

    /**
     * Session-scoped edit: applies the declaration constraint and returns the updated snapshot.
     * Keys are fully qualified ({@code domain.leaf}); nested leaves update their parent object.
     */
    public JsonNode update(JsonNode current, Map<String, String> changes, String actorId) {
        ObjectNode root = current == null || !current.isObject()
                ? objectMapper.createObjectNode()
                : current.deepCopy();
        JsonNode existingValues = root.get("values");
        ObjectNode values = existingValues instanceof ObjectNode object
                ? object : root.putObject("values");
        if (changes != null) {
            for (Map.Entry<String, String> change : changes.entrySet()) {
                applyChange(values, change.getKey(), change.getValue());
            }
        }
        Map<String, String> canonical = new TreeMap<>();
        values.fields().forEachRemaining(entry ->
                canonical.put(entry.getKey(), entry.getValue().path("v").asText("")));
        root.put("digest", digest(canonical));
        root.put("capturedAt", Instant.now().toString());
        root.put("updatedBy", actorId == null ? "" : actorId);
        return root;
    }

    // ------------------------------------------------------------------ resolve

    private void applyChange(ObjectNode values, String key, String raw) {
        int dot = key == null ? -1 : key.indexOf('.');
        if (dot < 0) {
            throw invalidKey(key);
        }
        String domain = key.substring(0, dot);
        String leaf = key.substring(dot + 1);
        KeyDecl declaration = registry.declaration(domain, leaf);
        if (declaration == null) {
            throw invalidKey(key);
        }
        String topLevel = declaration.topLevelKey();
        if (registry.isInstanceOnlyKey(domain, topLevel)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "SESSION_CONFIG_INSTANCE_ONLY",
                    key + " is instance-only; it cannot be changed inside a session");
        }
        String source = values.path(key).path("src")
                .asText(values.path(domain + "." + topLevel).path("src").asText("session"));
        if (leaf.indexOf('.') < 0) {
            Clamped clamped = clamp(declaration, raw, source, false);
            values.set(key, valueNode(clamped));
            return;
        }
        ObjectNode parent = parentObject(values, domain, topLevel);
        String childPath = leaf.substring(topLevel.length() + 1);
        Clamped clamped = clamp(declaration, raw, source, false);
        setPath(parent, childPath, clamped.value());
        values.set(domain + "." + topLevel,
                valueNode(new Clamped(parent.toString(), source, clamped.clamped(), clamped.clampedFrom())));
        values.set(key, valueNode(clamped));
    }

    private ObjectNode parentObject(ObjectNode values, String domain, String topLevel) {
        JsonNode entry = values.path(domain + "." + topLevel).path("v");
        if (entry.isTextual()) {
            try {
                JsonNode parsed = objectMapper.readTree(entry.asText());
                if (parsed instanceof ObjectNode object) {
                    return object;
                }
            } catch (Exception malformed) {
                log.warn("[LIFECYCLE] service=cp event=session_config_parent_unparsable key={} reason={}",
                        domain + "." + topLevel, malformed.getClass().getSimpleName());
            }
        }
        return objectMapper.createObjectNode();
    }

    private static void setPath(ObjectNode root, String path, String value) {
        int dot = path.indexOf('.');
        if (dot < 0) {
            root.put(path, value);
            return;
        }
        String head = path.substring(0, dot);
        JsonNode existing = root.get(head);
        ObjectNode child = existing instanceof ObjectNode object ? object : root.objectNode();
        root.set(head, child);
        setPath(child, path.substring(dot + 1), value);
    }

    private Map<String, String> mergedDomain(String domain, UUID user, UUID workspace,
                                             Map<String, Map<String, String>> layers) {
        if (CONTEXT_TEMPLATES.equals(domain)) {
            Map<String, String> merged = new LinkedHashMap<>();
            for (String layer : ConfigLayerResolver.DB_LAYERS_LOW_TO_HIGH) {
                layers.getOrDefault(layer, Map.of()).forEach((key, value) -> {
                    if (value != null && !value.isBlank()) {
                        merged.put(key, value);
                    }
                });
            }
            registry.defaults(domain).forEach(merged::putIfAbsent);
            return merged;
        }
        return configService.resolveDomain(domain, user, workspace);
    }

    private Map<String, Map<String, String>> layerEntries(String domain, UUID user, UUID workspace) {
        Map<String, Map<String, String>> layers = new LinkedHashMap<>();
        for (String layer : ConfigLayerResolver.DB_LAYERS_HIGH_TO_LOW) {
            layers.put(layer, configService.layerEntries(layer, domain, user, workspace));
        }
        return layers;
    }

    private static String sourceLayer(String key, Map<String, Map<String, String>> layers) {
        for (String layer : ConfigLayerResolver.DB_LAYERS_HIGH_TO_LOW) {
            String value = layers.getOrDefault(layer, Map.of()).get(key);
            if (value != null && !value.isBlank()) {
                return layer;
            }
        }
        return null;
    }

    private String defaultFor(String domain, String topLevel) {
        return registry.defaults(domain).get(topLevel);
    }

    private List<String> domains() {
        Set<String> domains = new LinkedHashSet<>();
        registry.all().forEach(row -> domains.add(row.domain()));
        return new ArrayList<>(domains);
    }

    // ------------------------------------------------------------------ clamp

    private Clamped clampTopLevel(String domain, String topLevel, String value, String source,
                                  boolean creating) {
        KeyDecl declaration = registry.declaration(domain, topLevel);
        if (declaration == null) {
            return new Clamped(value, source, false, null);
        }
        Clamped clamped = clamp(declaration, value, source, creating);
        if (!NON_SCALAR_TYPES.contains(declaration.type())) {
            return clamped;
        }
        // Nested declarations own the leaf values; clamp them inside the parent document too.
        List<KeyDecl> children = registry.rows(domain).stream()
                .filter(row -> row.key().startsWith(domain + "." + topLevel + "."))
                .toList();
        if (children.isEmpty() || !clamped.value().trim().startsWith("{")) {
            return clamped;
        }
        try {
            JsonNode parsed = objectMapper.readTree(clamped.value());
            if (!(parsed instanceof ObjectNode object)) {
                return clamped;
            }
            boolean anyClamped = clamped.clamped();
            String clampedFrom = clamped.clampedFrom();
            for (KeyDecl child : children) {
                String childPath = child.key().substring(domain.length() + topLevel.length() + 2);
                JsonNode existing = path(object, childPath);
                if (existing == null || existing.isNull()) {
                    continue;
                }
                Clamped childClamped = clamp(child, existing.asText(), source, creating);
                if (childClamped.clamped()) {
                    setPath(object, childPath, childClamped.value());
                    anyClamped = true;
                    clampedFrom = child.key();
                }
            }
            return new Clamped(object.toString(), source, anyClamped, clampedFrom);
        } catch (Exception malformed) {
            log.warn("[LIFECYCLE] service=cp event=session_config_object_unparsable key={} reason={}",
                    domain + "." + topLevel, malformed.getClass().getSimpleName());
            return clamped;
        }
    }

    private Clamped clamp(KeyDecl declaration, String raw, String source, boolean creating) {
        if (raw == null || raw.isBlank()) {
            return new Clamped(raw, source, false, null);
        }
        Constraint constraint = declaration.constraint();
        if (constraint == null) {
            return new Clamped(raw, source, false, null);
        }
        if (("int".equals(declaration.type()) || "number".equals(declaration.type()))
                && (constraint.min() != null || constraint.max() != null)) {
            BigDecimal value;
            try {
                value = new BigDecimal(raw.trim());
            } catch (NumberFormatException notNumeric) {
                return rejectOrKeep(declaration, raw, source, creating,
                        "is not a number; allowed " + range(constraint));
            }
            if (constraint.min() != null && value.compareTo(constraint.min()) < 0) {
                return outOfRange(declaration, raw, source, creating, constraint.min(), "min");
            }
            if (constraint.max() != null && value.compareTo(constraint.max()) > 0) {
                return outOfRange(declaration, raw, source, creating, constraint.max(), "max");
            }
        }
        if (constraint.enumValues() != null && !constraint.enumValues().isEmpty()
                && !constraint.enumValues().contains(raw)) {
            if ("clamp".equals(constraint.mode()) || creating) {
                String fallback = defaultFor(declaration.domain(), declaration.topLevelKey());
                String chosen = fallback != null && constraint.enumValues().contains(fallback)
                        ? fallback : constraint.enumValues().get(0);
                return new Clamped(chosen, source, true, raw);
            }
            throw outOfRangeError(declaration, raw, source, null,
                    "one of " + constraint.enumValues());
        }
        if ("array".equals(declaration.type()) && constraint.max() != null
                && raw.trim().startsWith("[")) {
            try {
                JsonNode array = objectMapper.readTree(raw);
                int max = constraint.max().intValue();
                if (array.isArray() && array.size() > max) {
                    if ("clamp".equals(constraint.mode()) || creating) {
                        var trimmed = objectMapper.createArrayNode();
                        for (int i = 0; i < max; i++) {
                            trimmed.add(array.get(i));
                        }
                        return new Clamped(trimmed.toString(), source, true, raw);
                    }
                    throw outOfRangeError(declaration, raw, source, constraint.max(),
                            "maxItems");
                }
            } catch (CpApiException rejected) {
                throw rejected;
            } catch (Exception malformed) {
                return new Clamped(raw, source, false, null);
            }
        }
        return new Clamped(raw, source, false, null);
    }

    private Clamped outOfRange(KeyDecl declaration, String raw, String source, boolean creating,
                               BigDecimal limit, String bound) {
        if (limit != null
                && ("clamp".equals(declaration.constraint().mode()) || creating)) {
            String clamped = limit.stripTrailingZeros().toPlainString();
            return new Clamped(clamped, source, true, raw);
        }
        return rejectOrKeep(declaration, raw, source, false,
                "is outside " + range(declaration.constraint()) + " (" + bound + ")");
    }

    private static CpApiException outOfRangeError(KeyDecl declaration, String raw, String source,
                                                  BigDecimal limit, String bound) {
        String allowed = limit == null ? bound : bound + "=" + limit.stripTrailingZeros().toPlainString();
        return new CpApiException(HttpStatus.BAD_REQUEST, "SESSION_CONFIG_OUT_OF_RANGE",
                declaration.key() + "=" + raw + " is outside the allowed " + allowed
                        + "; source layer=" + source + ", allowed range="
                        + range(declaration.constraint()) + ", mode=" + declaration.constraint().mode());
    }

    private Clamped rejectOrKeep(KeyDecl declaration, String raw, String source, boolean creating,
                                 String reason) {
        if (creating || "clamp".equals(declaration.constraint().mode())) {
            return new Clamped(raw, source, false, null);
        }
        throw new CpApiException(HttpStatus.BAD_REQUEST, "SESSION_CONFIG_OUT_OF_RANGE",
                declaration.key() + "=" + raw + " " + reason
                        + "; source layer=" + source + ", mode=" + declaration.constraint().mode());
    }

    private static String range(Constraint constraint) {
        List<String> parts = new ArrayList<>();
        if (constraint.min() != null) {
            parts.add("min=" + constraint.min().stripTrailingZeros().toPlainString());
        }
        if (constraint.max() != null) {
            parts.add("max=" + constraint.max().stripTrailingZeros().toPlainString());
        }
        if (constraint.enumValues() != null && !constraint.enumValues().isEmpty()) {
            parts.add("enum=" + constraint.enumValues());
        }
        return parts.isEmpty() ? "declared constraint" : String.join(", ", parts);
    }

    private static JsonNode path(ObjectNode root, String path) {
        JsonNode node = root;
        for (String part : path.split("\\.")) {
            if (node == null || !node.isObject()) {
                return null;
            }
            node = node.get(part);
        }
        return node;
    }

    private ObjectNode valueNode(Clamped clamped) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("v", clamped.value());
        node.put("src", clamped.source());
        node.put("clamped", clamped.clamped());
        if (clamped.clampedFrom() != null) {
            node.put("clampedFrom", clamped.clampedFrom());
        }
        return node;
    }

    private static String digest(Map<String, String> values) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            values.forEach((key, value) -> {
                sha.update(key.getBytes(StandardCharsets.UTF_8));
                sha.update((byte) 0);
                sha.update(value.getBytes(StandardCharsets.UTF_8));
                sha.update((byte) 0);
            });
            return HexFormat.of().formatHex(sha.digest());
        } catch (Exception unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    private static CpApiException invalidKey(String key) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "SESSION_CONFIG_UNKNOWN_KEY",
                "Unknown config key: " + key);
    }

    private static UUID uuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private record Clamped(String value, String source, boolean clamped, String clampedFrom) {}
}
