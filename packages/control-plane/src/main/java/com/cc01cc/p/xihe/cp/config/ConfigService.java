package com.cc01cc.p.xihe.cp.config;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * PLAN-0307: three-tier config resolution (workspace > user > instance) with
 * layer encapsulation (decision #19). Execution modules only ever consume the
 * merged effective view; layer concepts stay inside CP and the UI.
 */
@Service
public class ConfigService {

    @Autowired
    private org.springframework.beans.factory.ObjectProvider<com.cc01cc.p.xihe.cp.provider.service.ApiRequestTemplateService> apiRequestTemplates;

    /** Public policy aliases; the tables and decisions live in {@link ConfigPolicy}. */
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

    /**
     * task-1408: the generic read/meta gate is domain-level, but workspace-default/model-config
     * is readable even though only its template key is writable. Writes still go through
     * {@link #allowsTemplateOnlyWrite}; this helper only keeps the read face honest.
     */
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
    private ConfigJpaRepository repo;

    @Autowired
    private ConfigAuditWriter auditWriter;

    @Autowired
    private ProviderConnectionService providerConnectionService;

    @Autowired
    private org.springframework.context.ApplicationEventPublisher events;

    @Autowired
    private ConfigValidator configValidator;

    @Autowired
    private LlmProfileCodec llmProfiles;

    @Autowired
    private ConfigJsoncIo jsoncIo;

    /** PLAN-0556: administrator locks (read side only; writes go through ConfigLockAdminService). */
    @Autowired
    private ConfigLockService configLocks;

    @Autowired
    private EnvOverlayRegistry envOverlay;

    @Autowired
    private ObjectMapper objectMapper;

    // PLAN-0505 review D-2: transaction-scope advisory lock serializing config
    // read-modify-write (putLayerInternal) against cascade cleanup
    // (cleanupProfiles) for the same layer/domain/scope.
    @Autowired
    private EntityManager em;

    public record EffectiveConfig(String domain, String revision, String source,
                                  Map<String, String> entries) {}

    /** PLAN-0554: per-key read-only provenance for the config UI. */
    public record ConfigKeyMeta(String key, String source, boolean locked, boolean writable,
                                String reason, boolean instanceEligible, boolean defaultPresent,
                                boolean overridable, boolean adminLocked, String lockReason,
                                // task-1541: every declared bound beneath this storage row, per
                                // declared key. Clients render these and never infer a limit.
                                List<ConfigKeyBounds> bounds) {}

    /** PLAN-0556: whether a key may be locked, and why not when it may not. */
    public record Lockability(boolean lockable, String reason) {}

    // ------------------------------------------------------------------
    // Reads
    // ------------------------------------------------------------------

    /** Merged view for the current context; env overlay applied (decision #22). */
    public Map<String, String> resolveDomain(String domain, UUID userId, UUID workspaceId) {
        EffectiveConfig effective = effective(domain, userId, workspaceId);
        return effective.entries();
    }

    /**
     * task-167 (DSD-1519 R1) / DEV-017 §2: the merged read face of
     * {@code GET /api/v1/config/{domain}} (no {@code layer}).
     *
     * <p>Defaults come from the single {@code config_keys.default} column. There is no separate
     * read-face default table any more: {@link #resolveDomain} and this method therefore agree on
     * the fallback value a run would consume.</p>
     *
     * <p>A blank row counts as absent. Only the instance layer can delete a row; the user and
     * workspace layers clear by writing {@code ""} (they have no DELETE endpoint), so treating
     * {@code ""} as a value would pin the key to empty and make "cleared" indistinguishable from
     * "explicitly nothing".</p>
     */
    public Map<String, String> resolveDomainWithReadFaceDefaults(String domain, UUID userId, UUID workspaceId) {
        return mergeReadFaceDefaults(domain, resolveDomain(domain, userId, workspaceId));
    }

    /** Package-private so the read-face test can pin the merge without a database. */
    static Map<String, String> mergeReadFaceDefaults(String domain, Map<String, String> resolved) {
        return ConfigPolicy.mergeReadFaceDefaults(domain, resolved);
    }

    public String resolve(String domain, String key, UUID userId, UUID workspaceId) {
        return resolveInternal(domain, key, userId, workspaceId, true);
    }

    /**
     * task-1537 item 4: the same precedence chain as {@link #resolve} but <b>without</b> the
     * declared {@code default} fallback. Callers whose semantics are "the operator explicitly set
     * this" must use this method; a declared default is a documented fallback, not a configured
     * value, and conflating the two silently shadows stronger runtime evidence.
     *
     * <p>Concretely {@code model-config.defaults.maxInputTokens} declares 128000, while
     * {@code ContextService.resolveWindowTokens} prefers the window the provider actually reported
     * for this session. If this method fell back to the declared default it would always answer
     * 128000 and shadow a 1M-token model's own reported window.</p>
     */
    public String resolveConfigured(String domain, String key, UUID userId, UUID workspaceId) {
        return resolveInternal(domain, key, userId, workspaceId, false);
    }

    private String resolveInternal(String domain, String key, UUID userId, UUID workspaceId,
                                   boolean includeDeclaredDefault) {
        // PLAN-0307 T2.14 (P1-1): the single-key channel merges env first, so
        // env-locked keys cannot silently fall back to a DB value.
        String envValue = envOverlay.activeOverrides(domain).get(key);
        if (envValue != null) {
            return envValue;
        }
        // PLAN-0556: admin lock sits directly below env — the pinning instance
        // value outranks workspace/user rows (env still wins, decision #3).
        if (isAdminLocked(domain, key)) {
            String lockedValue = keyOf(repo.findByLayerAndDomainAndConfigKey("instance", domain, key));
            if (lockedValue != null) {
                return lockedValue;
            }
        }
        // D-928 / PLAN-0766: the hop order lives in ConfigLayerResolver
        // (workspace > workspace-default > user > instance).
        ConfigLayerResolver.LayerHit<String> hit = ConfigLayerResolver.firstConfigured(layer -> {
            if (ConfigLayerResolver.LAYER_WORKSPACE.equals(layer)) {
                return workspaceId == null ? null
                        : keyOf(repo.findByWorkspaceIdAndDomainAndConfigKey(workspaceId, domain, key));
            }
            if (ConfigLayerResolver.LAYER_USER.equals(layer)) {
                return userId == null ? null
                        : keyOf(repo.findByUserIdAndDomainAndConfigKey(userId, domain, key));
            }
            return keyOf(repo.findByLayerAndDomainAndConfigKey(layer, domain, key));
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

    /** Raw single-layer entries for the UI (?layer=...) — no env overlay, no defaults. */
    public Map<String, String> layerEntries(String layer, String domain, UUID userId, UUID workspaceId) {
        Map<String, String> result = new LinkedHashMap<>();
        for (ConfigEntity entity : rowsForLayer(layer, domain, userId, workspaceId)) {
            result.put(entity.getConfigKey(), entity.getConfigValue());
        }
        return result;
    }

    /**
     * PLAN-0307 T2.7 (decisions #3/#22/#37): run-payload delivery of explicit
     * single-layer rows for the given domains. Env-locked keys are omitted so
     * the receiver's env-derived base keeps winning (executor transparency);
     * domains without explicit rows are omitted entirely.
     */
    public Map<String, Map<String, String>> overrides(String layer, Collection<String> domains,
                                                       UUID userId, UUID workspaceId) {
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        for (String domain : domains) {
            rejectEffectiveContextTemplates(domain);
            Map<String, String> entries = layerEntries(layer, domain, userId, workspaceId);
            if (entries.isEmpty()) {
                continue;
            }
            Set<String> envLocked = envOverriddenKeys(domain);
            if (!envLocked.isEmpty()) {
                entries.keySet().removeIf(envLocked::contains);
            }
            // PLAN-0556: locked keys are delivered by the effective chain
            // (instance pin), never as a user/workspace override.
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

    /** Keys whose env overlay is currently active for the domain (decision #22). */
    public Set<String> envOverriddenKeys(String domain) {
        return envOverlay.activeOverrides(domain).keySet();
    }

    /** PLAN-0307 T2.14: env-effective values for the UI lock metadata (T2.17). */
    public Map<String, String> envOverridden(String domain) {
        return envOverlay.activeOverrides(domain);
    }

    // ------------------------------------------------------------------
    // PLAN-0556: administrator lock surface
    // ------------------------------------------------------------------

    /** Keys the lock page may offer: the domain's schema properties. */
    public java.util.SortedSet<String> candidateKeys(String domain) {
        return new java.util.TreeSet<>(ConfigKeyRegistry.current().topLevelKeys(domain));
    }

    /**
     * Decision #8: a key is lockable only when it is a schema scalar that could
     * otherwise be overridden — not env-backed, not instance-only, not a secret
     * and not part of a whole-unit (profile/template) domain.
     */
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
        // The declared lockable column is the SSOT; isReadableByNonAdmin keeps the historical
        // reason split (a key outside the overridable domain set answers NOT_OVERRIDABLE).
        if (!registry.lockable(domain, key) || !registry.isReadableByNonAdmin(domain)) {
            return new Lockability(false, "NOT_OVERRIDABLE");
        }
        return new Lockability(true, null);
    }

    /** Current instance-layer value for a key (lock page value display/edit seed). */
    public String instanceValue(String domain, String key) {
        return keyOf(repo.findByLayerAndDomainAndConfigKey("instance", domain, key));
    }

    public boolean isAdminLocked(String domain, String key) {
        return adminLockReasons(domain).containsKey(key);
    }

    /**
     * Lock rows for a domain, or an empty map when the domain can never hold a
     * lock (whole-unit/instance-only/non-overridable/schema-less). The guard
     * keeps hot single-key readers ({@code resolve} from usage/telemetry/summary)
     * off the lock table entirely.
     */
    private Map<String, String> adminLockReasons(String domain) {
        // task-1411：同理，dedicated 不再作为「无锁」的理由；`model-config.templates` 必须可锁。
        boolean applicable = ConfigPolicy.isAdminLockApplicable(domain);
        return applicable ? configLocks.lockReasons(domain) : Map.of();
    }

    private void rejectAdminLocked(String domain, java.util.Collection<String> keys) {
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
        rejectEffectiveContextTemplates(domain);
        Map<String, String> merged = new LinkedHashMap<>();
        List<ConfigEntity> rows = new ArrayList<>();
        String source = "default";

        // D-928 / PLAN-0766: merge low-to-high through the shared resolver order so the
        // workspace-default hop cannot drift from the single-key resolve() chain.
        for (String layer : ConfigLayerResolver.DB_LAYERS_LOW_TO_HIGH) {
            List<ConfigEntity> layerRows = rowsForLayer(layer, domain, userId, workspaceId);
            rows.addAll(layerRows);
            layerRows.forEach(e -> merged.put(e.getConfigKey(), e.getConfigValue()));
            if (!layerRows.isEmpty()) {
                source = layer;
            }
        }

        // PLAN-0556: an admin-locked key resolves to its instance pin, which
        // outranks user/workspace rows; the env overlay below still wins.
        Map<String, String> lockedKeys = adminLockReasons(domain);
        if (!lockedKeys.isEmpty()) {
            Map<String, String> instanceValues = new LinkedHashMap<>();
            rowsForLayer("instance", domain, null, null)
                    .forEach(e -> instanceValues.put(e.getConfigKey(), e.getConfigValue()));
            for (String lockedKey : lockedKeys.keySet()) {
                String pinned = instanceValues.get(lockedKey);
                if (pinned != null) {
                    merged.put(lockedKey, pinned);
                }
            }
        }

        if (applyEnvOverlay(domain, merged)) {
            source = "env";
        }

        ConfigPolicy.applyDefaults(domain, merged);
        if (ConfigPolicy.AGENT_CONFIG_DOMAIN.equals(domain)) {
            merged.keySet().removeAll(ConfigJsoncIo.RETIRED_AGENT_TEMPLATE_KEYS);
        }
        merged.keySet().removeIf(key -> !ConfigPolicy.isEffectiveKey(domain, key));
        return new EffectiveConfig(domain, revisionOf(rows), source, merged);
    }

    /**
     * PLAN-0554: per-key provenance for one layer. The result is computed from
     * the same rows/env/defaults used by {@link #effective}; nothing is cached.
     * User/workspace meta never exposes instance-only keys.
     */
    public List<ConfigKeyMeta> meta(String layer, String domain, UUID userId, UUID workspaceId) {
        boolean instanceLayer = "instance".equals(layer);
        boolean userLayer = "user".equals(layer);
        boolean workspaceDefaultLayer = "workspace-default".equals(layer);
        boolean workspaceLayer = "workspace".equals(layer);

        Map<String, String> instance = rowsToMap(rowsForLayer("instance", domain, null, null));
        Map<String, String> user = userLayer || workspaceDefaultLayer || workspaceLayer
            ? rowsToMap(rowsForLayer("user", domain, userId, null))
            : Map.of();
        Map<String, String> workspaceDefault = workspaceDefaultLayer || workspaceLayer
            ? rowsToMap(rowsForLayer("workspace-default", domain, null, null))
            : Map.of();
        Map<String, String> workspace = workspaceLayer
            ? rowsToMap(rowsForLayer("workspace", domain, null, workspaceId))
            : Map.of();
        Map<String, String> env = envOverlay.activeOverrides(domain);
        Map<String, String> defaults = ConfigPolicy.withReadFaceDefaults(domain, ConfigPolicy.codeDefaults(domain));
        Map<String, String> adminLocked = adminLockReasons(domain);

        /**
         * task-1411 批 A：可见键集合也按**键**判定 ——
         * 本层落库的键永远可见（含 explicit-only 键）；
         * 上层与 code default 只把「非 explicit-only」的键带进来。
         * 旧实现的 {@code if (explicitOnly)} 分支把整个域一刀切，并域后必然二选一。
         */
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
                : sourceFor(layer, key, instance, user, workspaceDefault, workspace, defaults);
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

    /** task-1411 批 A：某一层自己落库的键（不做任何回落）。 */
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
        // task-1923: a legacy row may still carry presets/templates after the dev library is
        // migrated. Meta/effective reads must not advertise them as live writable keys.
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

    private static String sourceFor(String layer, String key,
                                    Map<String, String> instance,
                                    Map<String, String> user,
                                    Map<String, String> workspaceDefault,
                                    Map<String, String> workspace,
                                    Map<String, String> defaults) {
        return switch (layer) {
            case "instance" -> instance.containsKey(key) ? "instance"
                : defaults.containsKey(key) ? "code" : "none";
            case "user" -> user.containsKey(key) ? "user"
                : instance.containsKey(key) ? "instance"
                : defaults.containsKey(key) ? "code" : "none";
            case "workspace-default" -> workspaceDefault.containsKey(key) ? "workspace-default"
                : user.containsKey(key) ? "user"
                : instance.containsKey(key) ? "instance"
                : defaults.containsKey(key) ? "code" : "none";
            case "workspace" -> workspace.containsKey(key) ? "workspace"
                : workspaceDefault.containsKey(key) ? "workspace-default"
                : user.containsKey(key) ? "user"
                : instance.containsKey(key) ? "instance"
                : defaults.containsKey(key) ? "code" : "none";
            default -> "none";
        };
    }

    private static void rejectEffectiveContextTemplates(String domain) {
        if ("context-templates".equals(domain)) {
            throw new ConfigAccessException("Context templates must be read from one explicit config layer");
        }
    }

    /**
     * task-1411 批 B：`model-config` 并掉了 `model-config`，但模板三个键仍由
     * {@code ApiRequestTemplateService} 承接（内置投影 / 发布校验 / 引用计数）。
     *
     * <p>转发从「按域」改成「按 key」：含模板键时先把这部分交给模板服务，剩下的键继续走通用路径
     * —— 否则 `model-config` 的 `profile` 会被送进模板校验，而模板服务的 KEYS 白名单只认三个键。</p>
     *
     * @return 仍需通用路径处理的键（可能为空）
     */
    private Map<String, String> forwardTemplateKeys(String layer, String domain, Map<String, String> entries,
                                                    String changedBy, UUID userId, UUID workspaceId,
                                                    String atomSource) {
        if (!MODEL_CONFIG_DOMAIN.equals(domain)) {
            return entries;
        }
        Map<String, String> templateEntries = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            if (TEMPLATE_KEYS.contains(entry.getKey())) {
                templateEntries.put(entry.getKey(), entry.getValue());
            }
        }
        if (templateEntries.isEmpty()) {
            return entries;
        }
        apiRequestTemplates.getObject().putLayer(layer, templateEntries, changedBy, userId, workspaceId, atomSource);
        if (templateEntries.size() == entries.size()) {
            return null;
        }
        Map<String, String> rest = new LinkedHashMap<>(entries);
        rest.keySet().removeAll(TEMPLATE_KEYS);
        return rest;
    }

    private boolean applyEnvOverlay(String domain, Map<String, String> merged) {
        // PLAN-0307 T2.14: overlay source is the registry (decision #22); the
        // merge chain stays env > workspace > user > instance > code default.
        Map<String, String> overrides = envOverlay.activeOverrides(domain);
        overrides.forEach(merged::put);
        return !overrides.isEmpty();
    }

    private static String revisionOf(List<ConfigEntity> rows) {
        long maxUpdatedAt = rows.stream()
            .map(ConfigEntity::getUpdatedAt)
            .filter(Objects::nonNull)
            .mapToLong(java.time.Instant::toEpochMilli)
            .max()
            .orElse(0L);
        return maxUpdatedAt + ":" + rows.size();
    }

    private static String keyOf(Optional<ConfigEntity> entity) {
        return entity.map(ConfigEntity::getConfigValue).orElse(null);
    }

    private List<ConfigEntity> rowsForLayer(String layer, String domain, UUID userId, UUID workspaceId) {
        List<ConfigEntity> rows = new ArrayList<>(switch (layer) {
            case "instance" -> repo.findByLayerAndDomain("instance", domain);
            case "workspace-default" -> repo.findByLayerAndDomain("workspace-default", domain);
            case "user" -> userId == null ? List.of() : repo.findByUserIdAndDomain(userId, domain);
            case "workspace" -> workspaceId == null ? List.of() : repo.findByWorkspaceIdAndDomain(workspaceId, domain);
            default -> List.of();
        });
        rows.sort(Comparator.comparing(ConfigEntity::getConfigKey));
        return rows;
    }

    // ------------------------------------------------------------------
    // Writes
    // ------------------------------------------------------------------

    @Transactional
    public void putLayer(String layer, String domain, Map<String, String> entries,
                         String changedBy, UUID userId, UUID workspaceId) {
        putLayer(layer, domain, entries, changedBy, userId, workspaceId, null);
    }

    /**
     * task-309: same write, tagged with the door whose atom gate authorized it ({@code h1}|{@code h2}|
     * {@code h3}). Callers without an atom gate pass {@code null} and keep the untagged overload.
     */
    @Transactional
    public void putLayer(String layer, String domain, Map<String, String> entries,
                         String changedBy, UUID userId, UUID workspaceId, String atomSource) {
        putLayerInternal(layer, domain, entries, changedBy, userId, workspaceId, false, atomSource);
    }

    /**
     * PLAN-0556: the lock endpoint is the only writer of a locked instance
     * value, so its value write bypasses the admin-lock guard while every other
     * guard (env, scope, schema, secrets, instructions) still applies.
     */
    @Transactional
    public void putInstanceLockValue(String domain, String key, String value, String changedBy) {
        putLayerInternal("instance", domain, Map.of(key, value), changedBy, null, null, true, null);
    }

    private void putLayerInternal(String layer, String domain, Map<String, String> entries,
                                  String changedBy, UUID userId, UUID workspaceId,
                                  boolean bypassAdminLock, String atomSource) {
        rejectRetiredContextTemplateWrite(domain);
        Set<String> envLocked = envOverriddenKeys(domain);
        if (!envLocked.isEmpty()) {
            List<String> lockedKeys = new ArrayList<>();
            for (String key : entries.keySet()) {
                if (envLocked.contains(key)) {
                    lockedKeys.add(key);
                }
            }
            if (!lockedKeys.isEmpty()) {
                lockedKeys.sort(String::compareTo);
                throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "CONFIG_ENV_LOCKED",
                    "Env-locked config keys cannot be written: " + String.join(", ", lockedKeys));
            }
        }
        if (!bypassAdminLock) {
            rejectAdminLocked(domain, entries.keySet());
        }
        // D-928 / PLAN-0766: the domain guard runs before any layer-specific dispatch so a
        // non-writable domain can never reach the template services through this layer.
        if (ConfigLayerResolver.LAYER_WORKSPACE_DEFAULT.equals(layer)
                && !ConfigPolicy.isWorkspaceDefaultWritableDomain(domain)
                && !allowsTemplateOnlyWrite(layer, domain, entries)) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "DOMAIN_NOT_WORKSPACE_WRITABLE",
                    "Domain is not writable at the workspace-default layer: " + domain);
        }
        entries = forwardTemplateKeys(layer, domain, entries, changedBy, userId, workspaceId, atomSource);
        if (entries == null) {
            return;
        }
        String scopeError = configValidator.validateLayerScope(layer, domain, entries, userId, workspaceId);
        if (scopeError != null) {
            throw new ConfigAccessException(scopeError);
        }
        configValidator.rejectProviderSecrets(domain, entries, ConfigOwnershipException::new);
        String instructionsError = configValidator.validateInstructionsScope(layer, domain, entries);
        if (instructionsError != null) {
            throw new ConfigAccessException(instructionsError);
        }
        Map<String, String> effectiveEntries = entries;
        Set<String> clearLlmKeys = new java.util.LinkedHashSet<>();
        if ("model-config".equals(domain)) {
            effectiveEntries = new LinkedHashMap<>(entries);
            // PLAN-0504: an empty profile value clears the layer row so the
            // layer inherits again (embedding round-4 item 1 semantics).
            // PLAN-0523 T2.1: imageProfile/modelParams follow the same
            // whole-unit clear semantics (blank clears; "{}" clears modelParams).
            String profileRaw = effectiveEntries.get("profile");
            if (profileRaw != null && profileRaw.isBlank()) {
                effectiveEntries.remove("profile");
                clearLlmKeys.add("profile");
            }
            String imageRaw = effectiveEntries.get("imageProfile");
            if (imageRaw != null && imageRaw.isBlank()) {
                effectiveEntries.remove("imageProfile");
                clearLlmKeys.add("imageProfile");
            }
            String modelParamsRaw = effectiveEntries.get("modelParams");
            if (modelParamsRaw != null
                    && (modelParamsRaw.isBlank() || modelParamsRaw.trim().equals("{}"))) {
                effectiveEntries.remove("modelParams");
                clearLlmKeys.add("modelParams");
            }
        }
        List<String> errors = configValidator.validateByDeclaration(domain, effectiveEntries);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(
                "Config declaration validation failed: " + String.join("; ", errors));
        }
        if ("model-config".equals(domain)) {
            configValidator.validateThresholdOrder(effectiveEntries);
        }
        if ("agent-config".equals(domain)) {
            configValidator.validateDefaultParticipants(layer, effectiveEntries);
        }
        if ("model-config".equals(domain)) {
            List<String> providerErrors = configValidator.validateProviderProfile(
                layer, effectiveEntries, userId, workspaceId);
            if (!providerErrors.isEmpty()) {
                throw new IllegalArgumentException(
                    "Provider validation failed: " + String.join("; ", providerErrors));
            }
        }
        if ("embedding".equals(domain)) {
            if (effectiveEntries.isEmpty()) {
                // An empty PUT replaces the layer profile with nothing: delete
                // the whole-unit row so the layer inherits again (round-4 item 1).
                deleteKey(layer, "embedding", "profile", changedBy, userId, workspaceId);
                return;
            }
            configValidator.validateEmbeddingLayer(layer, effectiveEntries);
        }
        putLayerInternal(layer, domain, effectiveEntries, changedBy, userId, workspaceId, atomSource);
        for (String key : clearLlmKeys) {
            deleteKey(layer, "model-config", key, changedBy, userId, workspaceId);
        }
        publishLoggingChanged(domain, layer);
    }

    /** PLAN-0307 T2.15: notify listeners after a logging instance-layer write. */
    private void publishLoggingChanged(String domain, String layer) {
        if ("logging".equals(domain) && "instance".equals(layer)) {
            events.publishEvent(new LoggingConfigChangedEvent("config-write"));
        }
    }

    // ------------------------------------------------------------------
    // PLAN-0504: model-config default profile (connection-level identity)
    // ------------------------------------------------------------------

    /** One complete model-config default profile unit. */
    public record LlmProfile(String providerId, String connectionKey, String model) {}

    /** Effective profile with the config layer it resolved from. */
    public record EffectiveLlmProfile(LlmProfile profile, String profileScope) {}

    /** Effective profile resolved to a concrete ready connection. */
    public record ResolvedLlmProfile(String providerId, String connectionKey, String model,
                                     String providerConnectionId, String connectionOwnerType,
                                     String connectionOwnerId, long connectionRevision,
                                     String profileScope) {}

    public LlmProfile parseLlmProfile(String raw) {
        return toApi(llmProfiles.parse(raw));
    }

    private static LlmProfile toApi(LlmProfileCodec.LlmProfile profile) {
        return profile == null ? null
                : new LlmProfile(profile.providerId(), profile.connectionKey(), profile.model());
    }

    public EffectiveLlmProfile effectiveLlmProfile(UUID userId, UUID workspaceId) {
        LlmProfileCodec.EffectiveLlmProfile effective = llmProfiles.effective(userId, workspaceId);
        return new EffectiveLlmProfile(toApi(effective.profile()), effective.profileScope());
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

    // ------------------------------------------------------------------
    // PLAN-0505: model-config.profile cleanup on connection delete
    // ------------------------------------------------------------------

    /** A profile row that points at the deleted connection, with its scope. */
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

    /**
     * PLAN-0505 cascade cleanup for one connection (T2.2): deletes every
     * profile row that {@link #profileImpact} would report. Idempotent on
     * missing rows; malformed rows are skipped (they neither match nor block).
     * Runs inside the caller's delete transaction; config audit rows are
     * written by the shared deleteKey path. The owner scope is locked with the
     * same domain advisory lock that {@code putLayerInternal} takes, so a
     * concurrent profile write cannot resurrect a row pointing at the deleted
     * connection (review D-2).
     */
    public int cleanupProfiles(String providerId, String connectionKey,
            String ownerType, UUID ownerId, String changedBy) {
        for (ProfileHit candidate : profileImpact(providerId, connectionKey, ownerType, ownerId)) {
            lockDomainScope(candidate.layer(), "model-config", candidate.userId(), candidate.workspaceId());
        }
        int removed = 0;
        for (ProfileHit hit : profileImpact(providerId, connectionKey, ownerType, ownerId)) {
            Optional<ConfigEntity> existing = findExisting(hit.layer(), "model-config", "profile",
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

    /**
     * PLAN-0505 review D-2: transaction advisory lock keyed by
     * {@code layer:scope:domain}, same derivation shape as
     * {@code ApiRequestTemplateService.lockScope} (different domain string, so
     * the two lock families never collide). Serializes config
     * read-modify-write ({@code putLayerInternal}) against cascade cleanup for
     * one scope; a writer holds at most its own scope's lock, and the delete
     * path takes owner scopes only, so no lock cycle is possible.
     */
    private void lockDomainScope(String layer, String domain, UUID userId, UUID workspaceId) {
        // PostgreSQL-only advisory lock, same dialect guard as
        // ApiRequestTemplateService.lockScope (H2 test databases lack the
        // function; there the pessimistic-row-lock-only semantics remain).
        if (em.getEntityManagerFactory().unwrap(org.hibernate.engine.spi.SessionFactoryImplementor.class)
                .getJdbcServices().getDialect() instanceof org.hibernate.dialect.PostgreSQLDialect) {
            String owner = layer + ":"
                    + ("user".equals(layer) ? userId : "workspace".equals(layer) ? workspaceId : "instance")
                    + ":" + domain;
            em.createNativeQuery("SELECT pg_advisory_xact_lock(hashtextextended(:owner, 0))")
                    .setParameter("owner", owner).getSingleResult();
        }
    }

    /** Layer/domain/scope violation (mapped to 403 by the controller). */
    public static class ConfigAccessException extends IllegalArgumentException {
        public ConfigAccessException(String message) {
            super(message);
        }
    }

    private void putLayerInternal(String layer, String domain, Map<String, String> entries,
                                  String changedBy, UUID userId, UUID workspaceId, String atomSource) {
        entries = forwardTemplateKeys(layer, domain, entries, changedBy, userId, workspaceId, atomSource);
        if (entries == null) {
            return;
        }
        lockDomainScope(layer, domain, userId, workspaceId);
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();

            Optional<ConfigEntity> existing = findExisting(layer, domain, key, userId, workspaceId);
            if (existing.isPresent()) {
                ConfigEntity entity = existing.get();
                String oldValue = entity.getConfigValue();
                entity.setConfigValue(value);
                entity.setUpdatedBy(changedBy);
                repo.save(entity);
                auditWriter.createAudit(entity, oldValue, value, changedBy, atomSource);
            } else {
                ConfigEntity entity = new ConfigEntity();
                entity.setLayer(layer);
                entity.setUserId("user".equals(layer) ? userId : null);
                entity.setWorkspaceId("workspace".equals(layer) ? workspaceId : null);
                entity.setDomain(domain);
                entity.setConfigKey(key);
                entity.setConfigValue(value);
                entity.setUpdatedBy(changedBy);
                repo.save(entity);
                auditWriter.createAudit(entity, null, value, changedBy, atomSource);
            }
        }
    }

    private Optional<ConfigEntity> findExisting(String layer, String domain, String key,
                                                UUID userId, UUID workspaceId) {
        return switch (layer) {
            case "instance" -> repo.findByLayerAndDomainAndConfigKey("instance", domain, key);
            case "workspace-default" -> repo.findByLayerAndDomainAndConfigKey("workspace-default", domain, key);
            case "user" -> repo.findByUserIdAndDomainAndConfigKey(userId, domain, key);
            case "workspace" -> repo.findByWorkspaceIdAndDomainAndConfigKey(workspaceId, domain, key);
            default -> Optional.empty();
        };
    }

    /**
     * task-344 / D-1213: what one whole-key clear actually removed. The number is part of the
     * response on purpose — clearing a shared layer's {@code providerModelBindings} wipes EVERY
     * connection's binding on that layer, and "you just removed N bindings" has to be readable by
     * the caller (a UI confirmation cannot quote a value it never receives).
     */
    public record ClearedKey(String key, int entries) {}

    @Transactional
    public ClearedKey deleteKey(String layer, String domain, String configKey, String changedBy,
                                UUID userId, UUID workspaceId) {
        return deleteKeyInternal(layer, domain, configKey, changedBy, userId, workspaceId, false);
    }

    /**
     * PLAN-0556: unlock-with-clear path — the lock row is deleted first, so this
     * removal is allowed to skip the admin-lock guard.
     */
    @Transactional
    public void deleteInstanceKeyUnlocked(String domain, String configKey, String changedBy) {
        deleteKeyInternal("instance", domain, configKey, changedBy, null, null, true);
    }

    private ClearedKey deleteKeyInternal(String layer, String domain, String configKey, String changedBy,
                                        UUID userId, UUID workspaceId, boolean bypassAdminLock) {
        rejectRetiredContextTemplateWrite(domain);
        if (!bypassAdminLock && isAdminLocked(domain, configKey)) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "CONFIG_KEY_LOCKED",
                    "Config key is locked by an administrator: " + configKey
                            + "; reason: " + adminLockReasons(domain).get(configKey));
        }
        // task-183: DELETE is a write too — the workspace-default layer must refuse domains
        // outside its four writable domains *before* the template-specific checks below, so
        // context-templates/model-config answer the same 400 as a PUT would.
        if (ConfigLayerResolver.LAYER_WORKSPACE_DEFAULT.equals(layer)
                && !ConfigPolicy.isWorkspaceDefaultWritableDomain(domain)) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "DOMAIN_NOT_WORKSPACE_WRITABLE",
                    "Domain is not writable at the workspace-default layer: " + domain);
        }
        String blockedReason = MODEL_CONFIG_DOMAIN.equals(domain) && TEMPLATE_KEYS.contains(configKey)
            ? ConfigPolicy.blockedClearReason(domain, configKey)
            : null;
        if (blockedReason != null) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "API_REQUEST_TEMPLATE_REVISION_IMMUTABLE",
                    "Config key cannot be cleared: " + blockedReason
                            + "; use the dedicated template/binding writer");
        }
        if ("embedding".equals(domain) && !"profile".equals(configKey)) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST", "Embedding config only has the whole profile unit");
        }
        Optional<ConfigEntity> existing = findExisting(layer, domain, configKey, userId, workspaceId);
        if (existing.isEmpty()) {
            // Idempotent by contract (openapi.yaml:3216): clearing a key that is not there still
            // answers 200, with an explicit zero instead of a silently missing field.
            return new ClearedKey(configKey, 0);
        }
        ConfigEntity entity = existing.get();
        int entries = clearedEntries(entity.getConfigValue());
        auditWriter.createAudit(entity, entity.getConfigValue(), null, changedBy);
        repo.delete(entity);
        publishLoggingChanged(domain, layer);
        return new ClearedKey(configKey, entries);
    }

    private static void rejectRetiredContextTemplateWrite(String domain) {
        if ("context-templates".equals(domain)) {
            throw new CpApiException(org.springframework.http.HttpStatus.GONE,
                    "CONTEXT_TEMPLATE_CONFIG_RETIRED",
                    "Context components are written on the API request template revision");
        }
    }

    /**
     * task-344: top-level entry count of the value a whole-key clear is about to remove.
     * {@code providerModelBindings} counts connection bindings, {@code connectionDefaultTemplates}
     * counts per-connection defaults; an unparsable or blank value counts as 0 (the row is still
     * deleted — the count only ever reports what was readable).
     */
    private int clearedEntries(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            JsonNode node = objectMapper.readTree(value);
            if (node.isObject() || node.isArray()) {
                return node.size();
            }
            return 1;
        } catch (JacksonException malformed) {
            return 0;
        }
    }

    public List<ConfigAuditEntity> getAuditLogByConfigId(String configId) {
        return auditWriter.getAuditLogByConfigId(configId);
    }

    /**
     * task-309: the ruling's only sanctioned consumer shape — "the most recent N rows for one
     * config". Unbounded reads of this table are exactly what a "no readers" table invites.
     */
    public List<ConfigAuditEntity> getAuditLogByConfigId(String configId, int limit) {
        return auditWriter.getAuditLogByConfigId(configId, limit);
    }

    // ------------------------------------------------------------------
    // Import / export (management plane, instance layer)
    // ------------------------------------------------------------------

    @Transactional
    public void importJsoncFromClasspath(String classpath, String layer, UUID userId, UUID workspaceId) {
        jsoncIo.importJsoncFromClasspath(classpath, layer, userId, workspaceId, this::putLayer);
    }

    /** PLAN-0307 T2.21: import outcome (credentials are never restored). */
    public record ImportReport(int imported, int skipped, List<String> warnings) {}

    @Transactional
    public ImportReport importJsonc(String jsoncContent, String layer, UUID userId, UUID workspaceId) {
        return importJsonc(jsoncContent, layer, userId, workspaceId, "import");
    }

    @Transactional
    public ImportReport importJsonc(String jsoncContent, String layer, UUID userId, UUID workspaceId,
                                    String changedBy) {
        return toApi(jsoncIo.importJsonc(
                jsoncContent, layer, userId, workspaceId, changedBy, this::putLayer));
    }

    public Optional<Map<String, String>> importDomainEntries(String jsoncContent, String domain) {
        return jsoncIo.importDomainEntries(jsoncContent, domain);
    }

    private static ImportReport toApi(ConfigJsoncIo.ImportReport report) {
        return new ImportReport(report.imported(), report.skipped(), report.warnings());
    }

    @Transactional
    public String exportJsonc(String layer, UUID userId, UUID workspaceId) {
        return exportJsonc(layer, userId, workspaceId, true);
    }

    /**
     * PLAN-0307 T2.21/T2.25: export = config KV (never key columns) + provider
     * connection metadata; `includeSecrets=false` additionally drops plaintext
     * credentials (ciphertext and key version are never exported either way).
     */
    @Transactional
    public String exportJsonc(String layer, UUID userId, UUID workspaceId, boolean includeSecrets) {
        return jsoncIo.exportJsonc(layer, userId, workspaceId, includeSecrets, this::rowsForLayer);
    }

    /** PLAN-0307 T2.25: connection count for the export audit record. */
    public long countProviderConnections() {
        return providerConnectionService.countForConfigExport();
    }


}
