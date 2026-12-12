package com.cc01cc.p.xihe.cp.config;

import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import jakarta.persistence.EntityManager;
import com.cc01cc.p.xihe.cp.config.entity.ConfigAuditEntity;
import com.cc01cc.p.xihe.cp.config.entity.ConfigEntity;
import com.cc01cc.p.xihe.cp.config.repository.ConfigJpaRepository;
import com.cc01cc.p.xihe.cp.provider.ProviderConnectionService;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class ConfigService {
    @Autowired
    org.springframework.beans.factory.ObjectProvider<com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService> apiRequestTemplates;
    public static final String MODEL_CONFIG_DOMAIN = ConfigPolicy.MODEL_CONFIG_DOMAIN;
    public static final String AGENT_CONFIG_DOMAIN = ConfigPolicy.AGENT_CONFIG_DOMAIN;
    public static final Set<String> TEMPLATE_KEYS = ConfigPolicy.TEMPLATE_KEYS;
    public static final Set<String> DOMAINS = ConfigPolicy.DOMAINS;
    public static final Set<String> UI_DOMAINS = ConfigPolicy.UI_DOMAINS;
    public static boolean isExplicitOnlyDomain(String domain) {
        return ConfigPolicy.isExplicitOnlyDomain(domain);
    }
    public static boolean isExplicitOnlyKey(String domain, String key) {
        return ConfigPolicy.isExplicitOnlyKey(domain, key);
    }
    public static boolean isTemplateOnlyWrite(String domain, Map<String, String> entries) {
        return ConfigPolicy.isTemplateOnlyWrite(domain, entries);
    }
    public static boolean allowsTemplateOnlyWrite(String layer, String domain, Map<String, String> entries) {
        return ConfigPolicy.allowsTemplateOnlyWrite(layer, domain, entries);
    }
    public static boolean isLayerWritable(String layer, String domain) {
        return ConfigPolicy.isLayerWritable(layer, domain);
    }
    public static boolean isLayerReadable(String layer, String domain) {
        return ConfigKeyRegistry.current().domainReadable(layer, domain);
    }
    public static boolean isInstanceOnlyKey(String domain, String key) {
        return ConfigPolicy.isInstanceOnlyKey(domain, key);
    }
    public static boolean isReadableByNonAdmin(String domain) {
        return ConfigPolicy.isReadableByNonAdmin(domain);
    }
    @Autowired
    ConfigJpaRepository repo;
    @Autowired
    ConfigAuditWriter auditWriter;
    @Autowired
    ProviderConnectionService providerConnectionService;
    @Autowired
    org.springframework.context.ApplicationEventPublisher events;
    @Autowired
    ConfigValidator configValidator;
    @Autowired
    LlmProfileCodec llmProfiles;
    @Autowired
    ConfigJsoncIo jsoncIo;
    @Autowired
    ConfigLockService configLocks;
    @Autowired
    EnvOverlayRegistry envOverlay;
    @Autowired
    ObjectMapper objectMapper;
    @Autowired
    EntityManager em;
    private final ConfigServiceSupport support = new ConfigServiceSupport(this);
    public record EffectiveConfig(String domain, String revision, String source,
                                  Map<String, String> entries) {}
    public record ConfigKeyMeta(String key, String source, boolean locked, boolean writable,
                                String reason, boolean instanceEligible, boolean defaultPresent,
                                boolean overridable, boolean adminLocked, String lockReason,
                                List<ConfigKeyBounds> bounds) {}
    public record Lockability(boolean lockable, String reason) {}
    public Map<String, String> resolveDomain(String domain, UUID userId, UUID workspaceId) {
        EffectiveConfig effective = effective(domain, userId, workspaceId);
        return effective.entries();
    }
    public Map<String, String> resolveDomainWithReadFaceDefaults(String domain, UUID userId, UUID workspaceId) {
        return mergeReadFaceDefaults(domain, resolveDomain(domain, userId, workspaceId));
    }
    static Map<String, String> mergeReadFaceDefaults(String domain, Map<String, String> resolved) {
        return ConfigPolicy.mergeReadFaceDefaults(domain, resolved);
    }
    public String resolve(String domain, String key, UUID userId, UUID workspaceId) {
        return resolveInternal(domain, key, userId, workspaceId, true);
    }
    public String resolveConfigured(String domain, String key, UUID userId, UUID workspaceId) {
        return resolveInternal(domain, key, userId, workspaceId, false);
    }
    private String resolveInternal(String domain, String key, UUID userId, UUID workspaceId,
                                   boolean includeDeclaredDefault) {
        String envValue = envOverlay.activeOverrides(domain).get(key);
        if (envValue != null) {
            return envValue;
        }
        if (isAdminLocked(domain, key)) {
            String lockedValue = ConfigServiceSupport.keyOf(repo.findByLayerAndDomainAndConfigKey("instance", domain, key));
            if (lockedValue != null) {
                return lockedValue;
            }
        }
        ConfigLayerResolver.LayerHit<String> hit = ConfigLayerResolver.firstConfigured(layer -> {
            if (ConfigLayerResolver.LAYER_WORKSPACE.equals(layer)) {
                return workspaceId == null ? null
                        : ConfigServiceSupport.keyOf(repo.findByWorkspaceIdAndDomainAndConfigKey(workspaceId, domain, key));
            }
            if (ConfigLayerResolver.LAYER_USER.equals(layer)) {
                return userId == null ? null
                        : ConfigServiceSupport.keyOf(repo.findByUserIdAndDomainAndConfigKey(userId, domain, key));
            }
            return ConfigServiceSupport.keyOf(repo.findByLayerAndDomainAndConfigKey(layer, domain, key));
        });
        if (hit.value() != null) {
            return hit.value();
        }
        if (!includeDeclaredDefault) {
            return null;
        }
        Map<String, String> defaults = ConfigPolicy.codeDefaults(domain);
        return defaults.get(key);
    }
    public Map<String, String> layerEntries(String layer, String domain, UUID userId, UUID workspaceId) {
        Map<String, String> result = new LinkedHashMap<>();
        for (ConfigEntity entity : support.rowsForLayer(layer, domain, userId, workspaceId)) {
            result.put(entity.getConfigKey(), entity.getConfigValue());
        }
        return result;
    }
    public Map<String, Map<String, String>> overrides(String layer, Collection<String> domains,
                                                       UUID userId, UUID workspaceId) {
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        for (String domain : domains) {
            ConfigServiceSupport.rejectEffectiveContextTemplates(domain);
            Map<String, String> entries = layerEntries(layer, domain, userId, workspaceId);
            if (entries.isEmpty()) {
                continue;
            }
            Set<String> envLocked = envOverriddenKeys(domain);
            if (!envLocked.isEmpty()) {
                entries.keySet().removeIf(envLocked::contains);
            }
            Set<String> adminLocked = adminLockReasons(domain).keySet();
            if (!adminLocked.isEmpty()) {
                entries.keySet().removeIf(adminLocked::contains);
            }
            if (!entries.isEmpty()) {
                result.put(domain, entries);
            }
        }
        return result;
    }
    public Set<String> envOverriddenKeys(String domain) {
        return envOverlay.activeOverrides(domain).keySet();
    }
    public Map<String, String> envOverridden(String domain) {
        return envOverlay.activeOverrides(domain);
    }
    public java.util.SortedSet<String> candidateKeys(String domain) {
        return new java.util.TreeSet<>(ConfigKeyRegistry.current().topLevelKeys(domain));
    }
    public Lockability lockability(String domain, String key) {
        ConfigKeyRegistry registry = ConfigKeyRegistry.current();
        if (!registry.isDeclared(domain, key)) {
            return new Lockability(false, "NO_SCHEMA");
        }
        if (ConfigPolicy.isProviderSecretKey(key)) {
            return new Lockability(false, "SECRET_KEY");
        }
        if (envOverlay.mappedKeys(domain).contains(key)) {
            return new Lockability(false, "ENV_LOCKED");
        }
        if (!registry.isScalar(domain, key)) {
            return new Lockability(false, "WHOLE_UNIT");
        }
        if (isInstanceOnlyKey(domain, key) || ConfigPolicy.isInstanceOnlyDomain(domain)) {
            return new Lockability(false, "INSTANCE_ONLY");
        }
        if (!registry.lockable(domain, key) || !registry.isReadableByNonAdmin(domain)) {
            return new Lockability(false, "NOT_OVERRIDABLE");
        }
        return new Lockability(true, null);
    }
    public String instanceValue(String domain, String key) {
        return ConfigServiceSupport.keyOf(repo.findByLayerAndDomainAndConfigKey("instance", domain, key));
    }
    public boolean isAdminLocked(String domain, String key) {
        return adminLockReasons(domain).containsKey(key);
    }
    Map<String, String> adminLockReasons(String domain) {
        boolean applicable = ConfigPolicy.isAdminLockApplicable(domain);
        return applicable ? configLocks.lockReasons(domain) : Map.of();
    }
    void rejectAdminLocked(String domain, java.util.Collection<String> keys) {
        Map<String, String> reasons = adminLockReasons(domain);
        if (reasons.isEmpty()) {
            return;
        }
        List<String> hit = keys.stream().filter(reasons::containsKey).sorted().toList();
        if (!hit.isEmpty()) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "CONFIG_KEY_LOCKED",
                    "Config keys are locked by an administrator: " + String.join(", ", hit)
                            + "; reason: " + reasons.get(hit.get(0)));
        }
    }
    public EffectiveConfig effective(String domain, UUID userId, UUID workspaceId) {
        ConfigServiceSupport.rejectEffectiveContextTemplates(domain);
        Map<String, String> merged = new LinkedHashMap<>();
        List<ConfigEntity> rows = new ArrayList<>();
        String source = "default";
        for (String layer : ConfigLayerResolver.DB_LAYERS_LOW_TO_HIGH) {
            List<ConfigEntity> layerRows = support.rowsForLayer(layer, domain, userId, workspaceId);
            rows.addAll(layerRows);
            layerRows.forEach(e -> merged.put(e.getConfigKey(), e.getConfigValue()));
            if (!layerRows.isEmpty()) {
                source = layer;
            }
        }
        Map<String, String> lockedKeys = adminLockReasons(domain);
        if (!lockedKeys.isEmpty()) {
            Map<String, String> instanceValues = new LinkedHashMap<>();
            support.rowsForLayer("instance", domain, null, null)
                    .forEach(e -> instanceValues.put(e.getConfigKey(), e.getConfigValue()));
            for (String lockedKey : lockedKeys.keySet()) {
                String pinned = instanceValues.get(lockedKey);
                if (pinned != null) {
                    merged.put(lockedKey, pinned);
                }
            }
        }
        if (support.applyEnvOverlay(domain, merged)) {
            source = "env";
        }
        ConfigPolicy.applyDefaults(domain, merged);
        if (ConfigPolicy.AGENT_CONFIG_DOMAIN.equals(domain)) {
            merged.keySet().removeAll(ConfigJsoncIo.RETIRED_AGENT_TEMPLATE_KEYS);
        }
        merged.keySet().removeIf(key -> !ConfigPolicy.isEffectiveKey(domain, key));
        return new EffectiveConfig(domain, ConfigServiceSupport.revisionOf(rows), source, merged);
    }
    public List<ConfigKeyMeta> meta(String layer, String domain, UUID userId, UUID workspaceId) {
        boolean instanceLayer = "instance".equals(layer);
        boolean userLayer = "user".equals(layer);
        boolean workspaceDefaultLayer = "workspace-default".equals(layer);
        boolean workspaceLayer = "workspace".equals(layer);
        Map<String, String> instance = rowsToMap(support.rowsForLayer("instance", domain, null, null));
        Map<String, String> user = userLayer || workspaceDefaultLayer || workspaceLayer
            ? rowsToMap(support.rowsForLayer("user", domain, userId, null))
            : Map.of();
        Map<String, String> workspaceDefault = workspaceDefaultLayer || workspaceLayer
            ? rowsToMap(support.rowsForLayer("workspace-default", domain, null, null))
            : Map.of();
        Map<String, String> workspace = workspaceLayer
            ? rowsToMap(support.rowsForLayer("workspace", domain, null, workspaceId))
            : Map.of();
        Map<String, String> env = envOverlay.activeOverrides(domain);
        Map<String, String> defaults = ConfigPolicy.withReadFaceDefaults(domain, ConfigPolicy.codeDefaults(domain));
        Map<String, String> adminLocked = adminLockReasons(domain);
        java.util.Set<String> keys = new java.util.TreeSet<>(
                ownLayerKeys(layer, domain, instance, user, workspaceDefault, workspace));
        java.util.Set<String> inherited = new java.util.TreeSet<>();
        switch (layer) {
            case "instance" -> inherited.addAll(defaults.keySet());
            case "user" -> {
                inherited.addAll(instance.keySet());
                inherited.addAll(defaults.keySet());
            }
            case "workspace-default" -> {
                inherited.addAll(user.keySet());
                inherited.addAll(instance.keySet());
                inherited.addAll(defaults.keySet());
            }
            case "workspace" -> {
                inherited.addAll(workspaceDefault.keySet());
                inherited.addAll(user.keySet());
                inherited.addAll(instance.keySet());
                inherited.addAll(defaults.keySet());
            }
            default -> { }
        }
        inherited.removeIf(key -> isExplicitOnlyKey(domain, key));
        keys.addAll(inherited);
        keys.addAll(env.keySet());
        List<ConfigKeyMeta> result = new ArrayList<>(keys.size());
        for (String key : keys) {
            if (!instanceLayer && isInstanceOnlyKey(domain, key)) {
                continue;
            }
            boolean locked = env.containsKey(key);
            boolean adminLockedKey = adminLocked.containsKey(key);
            String source = locked ? "env"
                : isExplicitOnlyKey(domain, key) ? explicitSource(layer, key, instance, user, workspaceDefault, workspace)
                : ConfigServiceSupport.sourceFor(layer, key, instance, user, workspaceDefault, workspace, defaults);
            boolean domainWritable = ConfigKeyRegistry.current().keyWritable(layer, domain, key);
            boolean instanceOnly = !instanceLayer && isInstanceOnlyKey(domain, key);
            boolean writable = domainWritable && !locked && !instanceOnly && !adminLockedKey;
            String reason = locked ? "ENV_LOCKED"
                : adminLockedKey ? "ADMIN_LOCKED"
                : !domainWritable ? "LAYER_NOT_WRITABLE"
                : instanceOnly ? "INSTANCE_ONLY" : null;
            boolean eligible = instanceLayer && !ConfigPolicy.isInstanceDedicatedDomain(domain);
            boolean overridable = instanceLayer
                && !isInstanceOnlyKey(domain, key)
                && !ConfigPolicy.isInstanceOnlyDomain(domain)
                && ConfigKeyRegistry.current().hasNonInstanceLayer(domain, key);
            result.add(new ConfigKeyMeta(key, source, locked, writable, reason, eligible,
                defaults.containsKey(key), overridable, adminLockedKey,
                adminLockedKey ? adminLocked.get(key) : null,
                ConfigKeyBounds.of(domain, key)));
        }
        return result;
    }
    private static Map<String, String> rowsToMap(List<ConfigEntity> rows) {
        Map<String, String> result = new LinkedHashMap<>();
        for (ConfigEntity row : rows) {
            result.put(row.getConfigKey(), row.getConfigValue());
        }
        return result;
    }
    private static Set<String> ownLayerKeys(String layer, String domain,
                                            Map<String, String> instance,
                                            Map<String, String> user,
                                            Map<String, String> workspaceDefault,
                                            Map<String, String> workspace) {
        Set<String> keys = switch (layer) {
            case "instance" -> new java.util.LinkedHashSet<>(instance.keySet());
            case "user" -> new java.util.LinkedHashSet<>(user.keySet());
            case "workspace-default" -> new java.util.LinkedHashSet<>(workspaceDefault.keySet());
            case "workspace" -> new java.util.LinkedHashSet<>(workspace.keySet());
            default -> new java.util.LinkedHashSet<>();
        };
        if (ConfigPolicy.AGENT_CONFIG_DOMAIN.equals(domain)) {
            keys.removeAll(ConfigJsoncIo.RETIRED_AGENT_TEMPLATE_KEYS);
        }
        return keys;
    }
    private static String explicitSource(String layer, String key,
                                          Map<String, String> instance,
                                          Map<String, String> user,
                                          Map<String, String> workspaceDefault,
                                          Map<String, String> workspace) {
        return switch (layer) {
            case "instance" -> instance.containsKey(key) ? "instance" : "none";
            case "user" -> user.containsKey(key) ? "user" : "none";
            case "workspace-default" -> workspaceDefault.containsKey(key) ? "workspace-default" : "none";
            case "workspace" -> workspace.containsKey(key) ? "workspace" : "none";
            default -> "none";
        };
    }
    @Transactional
    public void putLayer(String layer, String domain, Map<String, String> entries,
                         String changedBy, UUID userId, UUID workspaceId) {
        putLayer(layer, domain, entries, changedBy, userId, workspaceId, null);
    }
    @Transactional
    public void putLayer(String layer, String domain, Map<String, String> entries,
                         String changedBy, UUID userId, UUID workspaceId, String atomSource) {
        support.putLayerInternal(layer, domain, entries, changedBy, userId, workspaceId, false, atomSource);
    }
    @Transactional
    public void putInstanceLockValue(String domain, String key, String value, String changedBy) {
        support.putLayerInternal("instance", domain, Map.of(key, value), changedBy, null, null, true, null);
    }
    public record LlmProfile(String providerId, String connectionKey, String model) {}
    public record EffectiveLlmProfile(LlmProfile profile, String profileScope) {}
    public record ResolvedLlmProfile(String providerId, String connectionKey, String model,
                                     String providerConnectionId, String connectionOwnerType,
                                     String connectionOwnerId, long connectionRevision,
                                     String profileScope) {}
    public LlmProfile parseLlmProfile(String raw) {
        return ConfigServiceSupport.toApi(llmProfiles.parse(raw));
    }
    public EffectiveLlmProfile effectiveLlmProfile(UUID userId, UUID workspaceId) {
        LlmProfileCodec.EffectiveLlmProfile effective = llmProfiles.effective(userId, workspaceId);
        return new EffectiveLlmProfile(ConfigServiceSupport.toApi(effective.profile()), effective.profileScope());
    }
    public ResolvedLlmProfile resolveLlmProfile(UUID userId, UUID workspaceId) {
        LlmProfileCodec.ResolvedLlmProfile resolved = llmProfiles.resolve(userId, workspaceId);
        if (resolved == null) {
            return null;
        }
        return new ResolvedLlmProfile(resolved.providerId(), resolved.connectionKey(), resolved.model(),
                resolved.providerConnectionId(), resolved.connectionOwnerType(), resolved.connectionOwnerId(),
                resolved.connectionRevision(), resolved.profileScope());
    }
    public static class ConfigOwnershipException extends IllegalArgumentException {
        public ConfigOwnershipException(String message) {
            super(message);
        }
    }
    public record ProfileHit(String layer, UUID userId, UUID workspaceId) {}
    public List<ProfileHit> profileImpact(String providerId, String connectionKey,
            String ownerType, UUID ownerId) {
        List<ProfileHit> hits = new ArrayList<>();
        for (LlmProfileCodec.ProfileHit hit
                : llmProfiles.profileImpact(providerId, connectionKey, ownerType, ownerId)) {
            hits.add(new ProfileHit(hit.layer(), hit.userId(), hit.workspaceId()));
        }
        return hits;
    }
    public int cleanupProfiles(String providerId, String connectionKey,
            String ownerType, UUID ownerId, String changedBy) {
        for (ProfileHit candidate : profileImpact(providerId, connectionKey, ownerType, ownerId)) {
            support.lockDomainScope(candidate.layer(), "model-config", candidate.userId(), candidate.workspaceId());
        }
        int removed = 0;
        for (ProfileHit hit : profileImpact(providerId, connectionKey, ownerType, ownerId)) {
            Optional<ConfigEntity> existing = support.findExisting(hit.layer(), "model-config", "profile",
                    hit.userId(), hit.workspaceId());
            if (existing.isPresent()
                    && llmProfiles.targetsConnection(
                            existing.get().getConfigValue(), providerId, connectionKey)) {
                deleteKey(hit.layer(), "model-config", "profile", changedBy, hit.userId(), hit.workspaceId());
                removed++;
            }
        }
        return removed;
    }
    public static class ConfigAccessException extends IllegalArgumentException {
        public ConfigAccessException(String message) {
            super(message);
        }
    }
    public record ClearedKey(String key, int entries) {}
    @Transactional
    public ClearedKey deleteKey(String layer, String domain, String configKey, String changedBy,
                                UUID userId, UUID workspaceId) {
        return support.deleteKeyInternal(layer, domain, configKey, changedBy, userId, workspaceId, false);
    }
    @Transactional
    public void deleteInstanceKeyUnlocked(String domain, String configKey, String changedBy) {
        support.deleteKeyInternal("instance", domain, configKey, changedBy, null, null, true);
    }
    public List<ConfigAuditEntity> getAuditLogByConfigId(String configId) {
        return auditWriter.getAuditLogByConfigId(configId);
    }
    public List<ConfigAuditEntity> getAuditLogByConfigId(String configId, int limit) {
        return auditWriter.getAuditLogByConfigId(configId, limit);
    }
    @Transactional
    public void importJsoncFromClasspath(String classpath, String layer, UUID userId, UUID workspaceId) {
        jsoncIo.importJsoncFromClasspath(classpath, layer, userId, workspaceId, this::putLayer);
    }
    public record ImportReport(int imported, int skipped, List<String> warnings) {}
    @Transactional
    public ImportReport importJsonc(String jsoncContent, String layer, UUID userId, UUID workspaceId) {
        return importJsonc(jsoncContent, layer, userId, workspaceId, "import");
    }
    @Transactional
    public ImportReport importJsonc(String jsoncContent, String layer, UUID userId, UUID workspaceId,
                                    String changedBy) {
        return ConfigServiceSupport.toApi(jsoncIo.importJsonc(
                jsoncContent, layer, userId, workspaceId, changedBy, this::putLayer));
    }
    public Optional<Map<String, String>> importDomainEntries(String jsoncContent, String domain) {
        return jsoncIo.importDomainEntries(jsoncContent, domain);
    }
    @Transactional
    public String exportJsonc(String layer, UUID userId, UUID workspaceId) {
        return exportJsonc(layer, userId, workspaceId, true);
    }
    @Transactional
    public String exportJsonc(String layer, UUID userId, UUID workspaceId, boolean includeSecrets) {
        return jsoncIo.exportJsonc(layer, userId, workspaceId, includeSecrets, support::rowsForLayer);
    }
    public long countProviderConnections() {
        return providerConnectionService.countForConfigExport();
    }
}
