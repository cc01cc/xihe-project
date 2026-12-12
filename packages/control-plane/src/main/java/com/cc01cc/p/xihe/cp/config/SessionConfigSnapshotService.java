package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.config.ConfigKeyRegistry.KeyDecl;
import com.cc01cc.p.xihe.cp.chat.entity.SessionConfigOverrideEntity;
import com.cc01cc.p.xihe.cp.chat.repository.SessionConfigOverrideRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

@Service
public class SessionConfigSnapshotService {
    private final ConfigKeyRegistry registry;
    private final ConfigService configService;
    private final ConfigLayerBoundsService boundsService;
    private final SessionConfigOverrideRepository overrides;
    private final ObjectMapper objectMapper;
    public SessionConfigSnapshotService(ConfigKeyRegistry registry, ConfigService configService,
                                        ConfigLayerBoundsService boundsService,
                                        SessionConfigOverrideRepository overrides,
                                        ObjectMapper objectMapper) {
        this.registry = registry;
        this.configService = configService;
        this.boundsService = boundsService;
        this.overrides = overrides;
        this.objectMapper = objectMapper;
    }
    public JsonNode compute(String userId, String workspaceId) {
        return compute(userId, workspaceId, null);
    }
    public JsonNode compute(String userId, String workspaceId, UUID sessionId) {
        if (registry.all().isEmpty()) {
            throw new IllegalStateException(
                    "config_keys is not loaded; cannot snapshot the session configuration");
        }
        UUID user = uuidOrNull(userId);
        UUID workspace = uuidOrNull(workspaceId);
        Map<String, String> desired = sessionId == null
                ? Map.of() : desiredValues(sessionId);
        TreeMap<String, String> canonical = new TreeMap<>();
        TreeMap<String, String> boundRevisions = new TreeMap<>();
        ObjectNode values = objectMapper.createObjectNode();
        ObjectNode effectiveBoundsNode = objectMapper.createObjectNode();
        TreeMap<String, String> boundSignatures = new TreeMap<>();
        for (String domain : domains()) {
            Map<String, Map<String, String>> layers = layerEntries(domain, user, workspace);
            Map<String, String> merged = mergedDomain(domain, user, workspace);
            Map<String, ConfigEffectiveBounds> bounds =
                    boundsService.effectiveForDomain(domain, user, workspace);
            for (String topLevel : new TreeSet<>(registry.topLevelKeys(domain))) {
                if (!registry.sessionSurface(domain, topLevel)) {
                    continue;
                }
                String key = domain + "." + topLevel;
                ConfigEffectiveBounds effectiveBounds = bounds.getOrDefault(
                        key, bounds.getOrDefault(
                        topLevel, ConfigEffectiveBounds.declaredOnly(
                                registry.declaration(domain, topLevel))));
                boundRevisions.put(key, effectiveBounds.revision());
                boolean overridable = registry.sessionOverridable(domain, topLevel);
                ObjectNode boundsNode = boundsNode(effectiveBounds, overridable);
                effectiveBoundsNode.set(key, boundsNode);
                boundSignatures.put(key, effectiveBounds.revision()
                        + (overridable ? ":overridable" : ":guardrail"));
                String desiredValue = desired.get(key);
                String value = desiredValue != null && !desiredValue.isBlank()
                        ? desiredValue : merged.get(topLevel);
                if (value == null || value.isBlank()) {
                    continue;
                }
                String source = desiredValue != null ? "session" : sourceLayer(topLevel, layers);
                if (source == null) {
                    String declaredDefault = defaultFor(domain, topLevel);
                    source = declaredDefault != null && declaredDefault.equals(value)
                            ? "default" : "env";
                }
                SessionConfigClampSupport.Clamped clamped =
                        SessionConfigClampSupport.clampTopLevel(
                                registry.declaration(domain, topLevel), effectiveBounds,
                                value, desiredValue == null ? value : desiredValue, source, true,
                                configBoundsByDeclaredKey(domain, bounds), objectMapper);
                canonical.put(key, clamped.value());
                ObjectNode entry = valueNode(clamped);
                entry.set("bounds", boundsNode.deepCopy());
                values.set(key, entry);
            }
        }
        ObjectNode root = objectMapper.createObjectNode();
        root.put("digest", digest(canonical));
        root.put("boundsRevision", ConfigSnapshotDigest.sha256(boundRevisions.toString()));
        root.put("boundsSignature", ConfigSnapshotDigest.sha256(
                String.join("\n", boundSignatures.entrySet().stream()
                        .map(entry -> entry.getKey() + "=" + entry.getValue()).toList())));
        root.set("bounds", stringNode(boundRevisions));
        root.set("effectiveBounds", effectiveBoundsNode);
        root.put("capturedAt", Instant.now().toString());
        root.set("values", values);
        return root;
    }
    public JsonNode read(JsonNode snapshot) {
        if (snapshot == null || !snapshot.isObject()) {
            return snapshot;
        }
        ObjectNode root = (ObjectNode) snapshot.deepCopy();
        removeNonSurfaceKeys(root, "values");
        removeNonSurfaceKeys(root, "bounds");
        removeNonSurfaceKeys(root, "effectiveBounds");
        return root;
    }
    private void removeNonSurfaceKeys(ObjectNode root, String section) {
        JsonNode node = root.get(section);
        if (!(node instanceof ObjectNode object)) {
            return;
        }
        List<String> stale = new ArrayList<>();
        object.properties().forEach(entry -> {
            if (!isSessionSurfaceKey(entry.getKey())) {
                stale.add(entry.getKey());
            }
        });
        stale.forEach(object::remove);
    }
    private boolean isSessionSurfaceKey(String key) {
        int dot = key == null ? -1 : key.indexOf('.');
        if (dot <= 0) {
            return false;
        }
        return registry.sessionSurface(key.substring(0, dot), key.substring(dot + 1));
    }
    public JsonNode deriveForChild(JsonNode parentSnapshot, UUID parentSessionId) {
        requireFrozen(parentSnapshot, parentSessionId);
        ObjectNode root = (ObjectNode) parentSnapshot.deepCopy();
        JsonNode inherited = root.get("values");
        ObjectNode values = objectMapper.createObjectNode();
        if (inherited.isObject()) {
            inherited.properties().forEach(entry -> {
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
    @Transactional
    public JsonNode update(UUID sessionId, Map<String, String> changes,
                           String actorId, UUID userId, UUID workspaceId) {
        if (changes != null && !changes.isEmpty()) {
            validateAndStoreDesired(sessionId, changes, actorId, userId, workspaceId);
        }
        return compute(userId == null ? null : userId.toString(),
                workspaceId == null ? null : workspaceId.toString(), sessionId);
    }
    private void validateAndStoreDesired(UUID sessionId, Map<String, String> changes,
                                         String actorId, UUID userId, UUID workspaceId) {
        for (Map.Entry<String, String> change : changes.entrySet()) {
            declareSessionKey(change.getKey());
            KeyDecl declaration = declarationOf(change.getKey());
            if (!registry.sessionOverridable(declaration.domain(), declaration.topLevelKey())) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "SESSION_CONFIG_INSTANCE_ONLY",
                        change.getKey() + " is a guardrail; it cannot be changed inside a session");
            }
            ConfigEffectiveBounds bounds = boundsService.effective(declaration, userId, workspaceId);
            SessionConfigClampSupport.clamp(declaration, bounds, change.getValue(),
                    change.getValue(), "session", false);
        }
        for (Map.Entry<String, String> change : changes.entrySet()) {
            SessionConfigOverrideEntity row = overrides
                    .findBySessionIdAndConfigKey(sessionId, change.getKey())
                    .orElseGet(SessionConfigOverrideEntity::new);
            if (row.getSessionId() == null) {
                row.setSessionId(sessionId);
                row.setConfigKey(change.getKey());
            } else {
                row.setRevision(row.getRevision() + 1);
            }
            row.setValue(change.getValue());
            row.setUpdatedBy(actorId);
            overrides.save(row);
        }
    }
    private void declareSessionKey(String key) {
        int dot = key == null ? -1 : key.indexOf('.');
        if (dot < 0) {
            throw unknownKey(key);
        }
        KeyDecl declaration = registry.declaration(
                key.substring(0, dot), key.substring(dot + 1));
        if (declaration == null || !registry.sessionSurface(
                declaration.domain(), declaration.topLevelKey())) {
            throw unknownKey(key);
        }
    }
    private KeyDecl declarationOf(String key) {
        int dot = key.indexOf('.');
        KeyDecl declaration = registry.declaration(
                key.substring(0, dot), key.substring(dot + 1));
        if (declaration == null) {
            throw unknownKey(key);
        }
        return declaration;
    }
    @Transactional
    public JsonNode reset(UUID sessionId, String key, String actorId, UUID userId, UUID workspaceId) {
        declareSessionKey(key);
        KeyDecl declaration = declarationOf(key);
        if (!registry.sessionOverridable(declaration.domain(), declaration.topLevelKey())) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "SESSION_CONFIG_INSTANCE_ONLY",
                    key + " is a guardrail; a session cannot own a desired value for it");
        }
        overrides.deleteBySessionIdAndConfigKey(sessionId, key);
        return compute(userId == null ? null : userId.toString(),
                workspaceId == null ? null : workspaceId.toString(), sessionId);
    }
    private Map<String, String> desiredValues(UUID sessionId) {
        Map<String, String> desired = new LinkedHashMap<>();
        for (SessionConfigOverrideEntity row : overrides.findBySessionIdOrderByConfigKeyAsc(sessionId)) {
            desired.put(row.getConfigKey(), row.getValue());
        }
        return desired;
    }
    private Map<String, String> mergedDomain(String domain, UUID user, UUID workspace) {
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
    private static Map<String, ConfigEffectiveBounds> configBoundsByDeclaredKey(
            String domain, Map<String, ConfigEffectiveBounds> bounds) {
        Map<String, ConfigEffectiveBounds> declared = new LinkedHashMap<>();
        bounds.forEach((topLevel, effective) ->
                declared.put(domain + "." + topLevel, effective));
        return declared;
    }
    private List<String> domains() {
        Set<String> domains = new LinkedHashSet<>();
        registry.all().stream()
                .filter(KeyDecl::sessionSurface)
                .forEach(row -> domains.add(row.domain()));
        return new ArrayList<>(domains);
    }
    private ObjectNode valueNode(SessionConfigClampSupport.Clamped clamped) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("v", clamped.value());
        node.put("desired", clamped.desired());
        node.put("src", clamped.source());
        node.put("clamped", clamped.clamped());
        node.put("boundsRevision", clamped.boundsRevision());
        if (clamped.clampedBy() != null) {
            node.put("clampedBy", clamped.clampedBy());
        }
        if (clamped.clampedFrom() != null) {
            node.put("clampedFrom", clamped.clampedFrom());
        }
        return node;
    }
    private ObjectNode boundsNode(ConfigEffectiveBounds bounds, boolean overridable) {
        ObjectNode node = objectMapper.createObjectNode();
        if (bounds.min() != null) {
            node.put("min", bounds.min());
        }
        if (bounds.max() != null) {
            node.put("max", bounds.max());
        }
        if (bounds.enumValues() != null) {
            ArrayNode enums = node.putArray("enumValues");
            bounds.enumValues().forEach(enums::add);
        }
        if (bounds.allowlist() != null) {
            ArrayNode allowlist = node.putArray("allowlist");
            bounds.allowlist().forEach(allowlist::add);
        }
        if (bounds.pattern() != null && !bounds.pattern().isBlank()) {
            node.put("pattern", bounds.pattern());
        }
        node.put("mode", bounds.mode());
        node.put("revision", bounds.revision());
        node.put("overridable", overridable);
        node.put("instanceOnly", !overridable);
        ArrayNode sources = node.putArray("sources");
        bounds.sources().forEach(sources::add);
        return node;
    }
    private ObjectNode stringNode(Map<String, String> values) {
        ObjectNode node = objectMapper.createObjectNode();
        values.forEach(node::put);
        return node;
    }
    private static String digest(Map<String, String> values) {
        StringBuilder canonical = new StringBuilder();
        values.forEach((key, value) -> canonical.append(key).append('\0')
                .append(value).append('\0'));
        return ConfigSnapshotDigest.sha256(canonical.toString());
    }
    private static CpApiException unknownKey(String key) {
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
}
