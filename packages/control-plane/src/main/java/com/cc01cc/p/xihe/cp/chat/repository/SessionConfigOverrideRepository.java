package com.cc01cc.p.xihe.cp.chat.repository;

import com.cc01cc.p.xihe.cp.chat.entity.SessionConfigOverrideEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** task-1859: Session desired values, independent from the effective snapshot. */
public interface SessionConfigOverrideRepository
        extends JpaRepository<SessionConfigOverrideEntity, SessionConfigOverrideEntity.Key> {

    List<SessionConfigOverrideEntity> findBySessionIdOrderByConfigKeyAsc(UUID sessionId);

    Optional<SessionConfigOverrideEntity> findBySessionIdAndConfigKey(UUID sessionId, String configKey);

    void deleteBySessionIdAndConfigKey(UUID sessionId, String configKey);
}
