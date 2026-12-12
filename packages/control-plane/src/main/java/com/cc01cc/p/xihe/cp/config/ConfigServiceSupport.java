package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.config.entity.ConfigEntity;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/** Extracted helpers. */
final class ConfigServiceSupport {
    private static final Logger logger = LoggerFactory.getLogger(ConfigService.class);
    private final ConfigService owner;

    ConfigServiceSupport(ConfigService owner) {
        this.owner = owner;
    }
    static String sourceFor(String layer, String key,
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
    static void rejectEffectiveContextTemplates(String domain) {
        if ("context-templates".equals(domain)) {
            throw new ConfigService.ConfigAccessException("Context templates must be read from one explicit config layer");
        }
    }
    Map<String, String> forwardTemplateKeys(String layer, String domain, Map<String, String> entries,
                                                    String changedBy, UUID userId, UUID workspaceId,
                                                    String atomSource) {
        if (!ConfigService.MODEL_CONFIG_DOMAIN.equals(domain)) {
            return entries;
        }
        Map<String, String> templateEntries = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            if (ConfigService.TEMPLATE_KEYS.contains(entry.getKey())) {
                templateEntries.put(entry.getKey(), entry.getValue());
            }
        }
        if (templateEntries.isEmpty()) {
            return entries;
        }
        owner.apiRequestTemplates.getObject().putLayer(layer, templateEntries, changedBy, userId, workspaceId, atomSource);
        if (templateEntries.size() == entries.size()) {
            return null;
        }
        Map<String, String> rest = new LinkedHashMap<>(entries);
        rest.keySet().removeAll(ConfigService.TEMPLATE_KEYS);
        return rest;
    }
    boolean applyEnvOverlay(String domain, Map<String, String> merged) {
        Map<String, String> overrides = owner.envOverlay.activeOverrides(domain);
        overrides.forEach(merged::put);
        return !overrides.isEmpty();
    }
    static String revisionOf(List<ConfigEntity> rows) {
        long maxUpdatedAt = rows.stream()
            .map(ConfigEntity::getUpdatedAt)
            .filter(Objects::nonNull)
            .mapToLong(java.time.Instant::toEpochMilli)
            .max()
            .orElse(0L);
        return maxUpdatedAt + ":" + rows.size();
    }
    static String keyOf(Optional<ConfigEntity> entity) {
        return entity.map(ConfigEntity::getConfigValue).orElse(null);
    }
    List<ConfigEntity> rowsForLayer(String layer, String domain, UUID userId, UUID workspaceId) {
        List<ConfigEntity> rows = new ArrayList<>(switch (layer) {
            case "instance" -> owner.repo.findByLayerAndDomain("instance", domain);
            case "workspace-default" -> owner.repo.findByLayerAndDomain("workspace-default", domain);
            case "user" -> userId == null ? List.of() : owner.repo.findByUserIdAndDomain(userId, domain);
            case "workspace" -> workspaceId == null ? List.of() : owner.repo.findByWorkspaceIdAndDomain(workspaceId, domain);
            default -> List.of();
        });
        rows.sort(Comparator.comparing(ConfigEntity::getConfigKey));
        return rows;
    }
    void putLayerInternal(String layer, String domain, Map<String, String> entries,
                                  String changedBy, UUID userId, UUID workspaceId,
                                  boolean bypassAdminLock, String atomSource) {
        rejectRetiredContextTemplateWrite(domain);
        Set<String> envLocked = owner.envOverriddenKeys(domain);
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
            owner.rejectAdminLocked(domain, entries.keySet());
        }
        if (ConfigLayerResolver.LAYER_WORKSPACE_DEFAULT.equals(layer)
                && !ConfigPolicy.isWorkspaceDefaultWritableDomain(domain)
                && !ConfigService.allowsTemplateOnlyWrite(layer, domain, entries)) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "DOMAIN_NOT_WORKSPACE_WRITABLE",
                    "Domain is not writable at the workspace-default layer: " + domain);
        }
        entries = forwardTemplateKeys(layer, domain, entries, changedBy, userId, workspaceId, atomSource);
        if (entries == null) {
            return;
        }
        String scopeError = owner.configValidator.validateLayerScope(layer, domain, entries, userId, workspaceId);
        if (scopeError != null) {
            throw new ConfigService.ConfigAccessException(scopeError);
        }
        owner.configValidator.rejectProviderSecrets(domain, entries, ConfigService.ConfigOwnershipException::new);
        String instructionsError = owner.configValidator.validateInstructionsScope(layer, domain, entries);
        if (instructionsError != null) {
            throw new ConfigService.ConfigAccessException(instructionsError);
        }
        Map<String, String> effectiveEntries = entries;
        Set<String> clearLlmKeys = new java.util.LinkedHashSet<>();
        if ("model-config".equals(domain)) {
            effectiveEntries = new LinkedHashMap<>(entries);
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
        List<String> errors = owner.configValidator.validateByDeclaration(domain, effectiveEntries);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(
                "Config declaration validation failed: " + String.join("; ", errors));
        }
        if ("model-config".equals(domain)) {
            owner.configValidator.validateThresholdOrder(effectiveEntries);
        }
        if ("agent-config".equals(domain)) {
            owner.configValidator.validateDefaultParticipants(layer, effectiveEntries);
        }
        if ("model-config".equals(domain)) {
            List<String> providerErrors = owner.configValidator.validateProviderProfile(
                layer, effectiveEntries, userId, workspaceId);
            if (!providerErrors.isEmpty()) {
                throw new IllegalArgumentException(
                    "Provider validation failed: " + String.join("; ", providerErrors));
            }
        }
        if ("embedding".equals(domain)) {
            if (effectiveEntries.isEmpty()) {
                owner.deleteKey(layer, "embedding", "profile", changedBy, userId, workspaceId);
                return;
            }
            owner.configValidator.validateEmbeddingLayer(layer, effectiveEntries);
        }
        putLayerInternal(layer, domain, effectiveEntries, changedBy, userId, workspaceId, atomSource);
        for (String key : clearLlmKeys) {
            owner.deleteKey(layer, "model-config", key, changedBy, userId, workspaceId);
        }
        publishLoggingChanged(domain, layer);
    }
    void publishLoggingChanged(String domain, String layer) {
        if ("logging".equals(domain) && "instance".equals(layer)) {
            owner.events.publishEvent(new LoggingConfigChangedEvent("config-write"));
        }
    }
    static ConfigService.LlmProfile toApi(LlmProfileCodec.LlmProfile profile) {
        return profile == null ? null
                : new ConfigService.LlmProfile(profile.providerId(), profile.connectionKey(), profile.model());
    }
    void lockDomainScope(String layer, String domain, UUID userId, UUID workspaceId) {
        if (owner.em.getEntityManagerFactory().unwrap(org.hibernate.engine.spi.SessionFactoryImplementor.class)
                .getJdbcServices().getDialect() instanceof org.hibernate.dialect.PostgreSQLDialect) {
            String lockOwner = layer + ":"
                    + ("user".equals(layer) ? userId : "workspace".equals(layer) ? workspaceId : "instance")
                    + ":" + domain;
            this.owner.em.createNativeQuery("SELECT pg_advisory_xact_lock(hashtextextended(:owner, 0))")
                    .setParameter("owner", lockOwner).getSingleResult();
        }
    }
    void putLayerInternal(String layer, String domain, Map<String, String> entries,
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
                owner.repo.save(entity);
                owner.auditWriter.createAudit(entity, oldValue, value, changedBy, atomSource);
            } else {
                ConfigEntity entity = new ConfigEntity();
                entity.setLayer(layer);
                entity.setUserId("user".equals(layer) ? userId : null);
                entity.setWorkspaceId("workspace".equals(layer) ? workspaceId : null);
                entity.setDomain(domain);
                entity.setConfigKey(key);
                entity.setConfigValue(value);
                entity.setUpdatedBy(changedBy);
                owner.repo.save(entity);
                owner.auditWriter.createAudit(entity, null, value, changedBy, atomSource);
            }
        }
    }
    Optional<ConfigEntity> findExisting(String layer, String domain, String key,
                                                UUID userId, UUID workspaceId) {
        return switch (layer) {
            case "instance" -> owner.repo.findByLayerAndDomainAndConfigKey("instance", domain, key);
            case "workspace-default" -> owner.repo.findByLayerAndDomainAndConfigKey("workspace-default", domain, key);
            case "user" -> owner.repo.findByUserIdAndDomainAndConfigKey(userId, domain, key);
            case "workspace" -> owner.repo.findByWorkspaceIdAndDomainAndConfigKey(workspaceId, domain, key);
            default -> Optional.empty();
        };
    }
    ConfigService.ClearedKey deleteKeyInternal(String layer, String domain, String configKey, String changedBy,
                                        UUID userId, UUID workspaceId, boolean bypassAdminLock) {
        rejectRetiredContextTemplateWrite(domain);
        if (!bypassAdminLock && owner.isAdminLocked(domain, configKey)) {
            throw new CpApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "CONFIG_KEY_LOCKED",
                    "Config key is locked by an administrator: " + configKey
                            + "; reason: " + owner.adminLockReasons(domain).get(configKey));
        }
        if (ConfigLayerResolver.LAYER_WORKSPACE_DEFAULT.equals(layer)
                && !ConfigPolicy.isWorkspaceDefaultWritableDomain(domain)) {
            throw new CpApiException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "DOMAIN_NOT_WORKSPACE_WRITABLE",
                    "Domain is not writable at the workspace-default layer: " + domain);
        }
        String blockedReason = ConfigService.MODEL_CONFIG_DOMAIN.equals(domain) && ConfigService.TEMPLATE_KEYS.contains(configKey)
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
            return new ConfigService.ClearedKey(configKey, 0);
        }
        ConfigEntity entity = existing.get();
        int entries = clearedEntries(entity.getConfigValue());
        owner.auditWriter.createAudit(entity, entity.getConfigValue(), null, changedBy);
        owner.repo.delete(entity);
        publishLoggingChanged(domain, layer);
        return new ConfigService.ClearedKey(configKey, entries);
    }
    static void rejectRetiredContextTemplateWrite(String domain) {
        if ("context-templates".equals(domain)) {
            throw new CpApiException(org.springframework.http.HttpStatus.GONE,
                    "CONTEXT_TEMPLATE_CONFIG_RETIRED",
                    "Context components are written on the API request template revision");
        }
    }
    int clearedEntries(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            JsonNode node = owner.objectMapper.readTree(value);
            if (node.isObject() || node.isArray()) {
                return node.size();
            }
            return 1;
        } catch (JacksonException malformed) {
            return 0;
        }
    }
    static ConfigService.ImportReport toApi(ConfigJsoncIo.ImportReport report) {
        return new ConfigService.ImportReport(report.imported(), report.skipped(), report.warnings());
    }
}
