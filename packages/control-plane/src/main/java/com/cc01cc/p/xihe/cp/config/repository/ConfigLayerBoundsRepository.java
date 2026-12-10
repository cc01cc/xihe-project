package com.cc01cc.p.xihe.cp.config.repository;

import com.cc01cc.p.xihe.cp.config.entity.ConfigLayerBoundsEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** task-1859: per-layer narrowing bounds. */
public interface ConfigLayerBoundsRepository extends JpaRepository<ConfigLayerBoundsEntity, UUID> {

    List<ConfigLayerBoundsEntity> findByConfigKeyOrderByLayerAscScopeIdAsc(String configKey);

    Optional<ConfigLayerBoundsEntity> findByLayerAndScopeIdAndConfigKey(
            String layer, String scopeId, String configKey);

    List<ConfigLayerBoundsEntity> findByConfigKeyIn(Iterable<String> configKeys);
}
