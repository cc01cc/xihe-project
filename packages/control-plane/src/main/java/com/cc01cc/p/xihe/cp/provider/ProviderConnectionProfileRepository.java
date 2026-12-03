package com.cc01cc.p.xihe.cp.provider;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface ProviderConnectionProfileRepository
        extends JpaRepository<ProviderConnectionProfileEntity, UUID> {
}
