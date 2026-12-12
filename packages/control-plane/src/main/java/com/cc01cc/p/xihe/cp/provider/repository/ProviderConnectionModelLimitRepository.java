package com.cc01cc.p.xihe.cp.provider.repository;

import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnectionModelLimit;
import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnectionModelLimitId;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

/** Read-only access to the per-model limit overrides. */
public interface ProviderConnectionModelLimitRepository
        extends JpaRepository<ProviderConnectionModelLimit, ProviderConnectionModelLimitId> {

    List<ProviderConnectionModelLimit> findByConnectionId(UUID connectionId);
}
