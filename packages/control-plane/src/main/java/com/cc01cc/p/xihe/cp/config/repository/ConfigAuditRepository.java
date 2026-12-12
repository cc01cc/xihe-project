package com.cc01cc.p.xihe.cp.config.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import com.cc01cc.p.xihe.cp.config.entity.ConfigAuditEntity;

import java.time.Instant;
import java.util.UUID;
import java.util.List;

public interface ConfigAuditRepository extends JpaRepository<ConfigAuditEntity, UUID> {

    List<ConfigAuditEntity> findByConfigIdOrderByChangedAtDesc(String configId);

    /** One config's most recent N rows — the only consumer use case; the caller clamps N. */
    List<ConfigAuditEntity> findByConfigIdOrderByChangedAtDesc(String configId, org.springframework.data.domain.Pageable pageable);

    void deleteByChangedAtBefore(Instant before);
}
