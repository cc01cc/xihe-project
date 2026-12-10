package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.config.entity.ConfigLayerBoundsEntity;
import com.cc01cc.p.xihe.cp.config.repository.ConfigLayerBoundsRepository;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * task-1859: reads layer bounds for the addressed scope and hands them to the pure intersection.
 *
 * <p>Only bounds that actually apply are loaded: instance and workspace-default always; the user
 * row only when a user id is addressed; the workspace row only when a workspace id is addressed.
 * A Session never resolves its own bounds — it only stores the effective result for its context.</p>
 */
@Service
public class ConfigLayerBoundsService {

    private final ConfigLayerBoundsRepository repository;
    private final ConfigKeyRegistry registry;

    public ConfigLayerBoundsService(ConfigLayerBoundsRepository repository,
                                    ConfigKeyRegistry registry) {
        this.repository = repository;
        this.registry = registry;
    }

    /** Effective bounds for every session-surface top-level key of one domain. */
    public Map<String, ConfigEffectiveBounds> effectiveForDomain(
            String domain, UUID userId, UUID workspaceId) {
        Map<String, ConfigEffectiveBounds> bounds = new LinkedHashMap<>();
        for (String topLevel : registry.topLevelKeys(domain)) {
            ConfigKeyRegistry.KeyDecl declaration = registry.declaration(domain, topLevel);
            if (declaration == null) {
                continue;
            }
            bounds.put(declaration.key(), effective(declaration, userId, workspaceId));
        }
        return bounds;
    }

    public ConfigEffectiveBounds effective(ConfigKeyRegistry.KeyDecl declaration,
                                           UUID userId, UUID workspaceId) {
        List<ConfigLayerBoundsEntity> rows =
                repository.findByConfigKeyOrderByLayerAscScopeIdAsc(declaration.key());
        List<ConfigEffectiveBounds.LayerBound> applicable = new ArrayList<>();
        for (ConfigLayerBoundsEntity row : rows) {
            if (applies(row, userId, workspaceId)) {
                applicable.add(toBound(row));
            }
        }
        return ConfigEffectiveBounds.intersect(declaration, applicable);
    }

    /**
     * The layer/scope rows are stored once; scoping happens here so the repository stays a plain
     * lookup and no second bound table is introduced.
     */
    private static boolean applies(ConfigLayerBoundsEntity row, UUID userId, UUID workspaceId) {
        return switch (row.getLayer()) {
            case ConfigLayerResolver.LAYER_INSTANCE,
                 ConfigLayerResolver.LAYER_WORKSPACE_DEFAULT -> true;
            case ConfigLayerResolver.LAYER_USER ->
                    userId != null && userId.toString().equals(row.getScopeId());
            case ConfigLayerResolver.LAYER_WORKSPACE ->
                    workspaceId != null && workspaceId.toString().equals(row.getScopeId());
            default -> false;
        };
    }

    private static ConfigEffectiveBounds.LayerBound toBound(ConfigLayerBoundsEntity row) {
        return new ConfigEffectiveBounds.LayerBound(
                row.getLayer(), row.getScopeId(), row.getMinValue(), row.getMaxValue(),
                strings(row.getEnumValues()), strings(row.getAllowlist()),
                row.getPattern(), row.getMode());
    }

    private static List<String> strings(String[] values) {
        return values == null ? null : List.copyOf(Arrays.asList(values));
    }

    public record BoundChange(String layer, UUID userId, UUID workspaceId, BigDecimal min,
                              BigDecimal max, List<String> enumValues, List<String> allowlist,
                              String pattern, String mode) {}
}
