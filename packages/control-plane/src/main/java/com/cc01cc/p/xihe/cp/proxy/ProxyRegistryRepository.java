package com.cc01cc.p.xihe.cp.proxy;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ProxyRegistryRepository extends JpaRepository<ProxyRegistryEntry, UUID> {

    Optional<ProxyRegistryEntry> findByProxyKey(String proxyKey);

    List<ProxyRegistryEntry> findByExitKindOrderByProxyKeyAsc(String exitKind);

    long countByProxyKey(String proxyKey);
}
