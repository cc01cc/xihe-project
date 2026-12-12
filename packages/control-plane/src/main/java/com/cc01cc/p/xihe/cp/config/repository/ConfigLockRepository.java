package com.cc01cc.p.xihe.cp.config.repository;

import com.cc01cc.p.xihe.cp.config.entity.ConfigLockEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ConfigLockRepository extends JpaRepository<ConfigLockEntity, UUID> {
    List<ConfigLockEntity> findByDomainOrderByConfigKeyAsc(String domain);
    List<ConfigLockEntity> findAllByOrderByDomainAscConfigKeyAsc();
    Optional<ConfigLockEntity> findByDomainAndConfigKey(String domain, String configKey);
}
