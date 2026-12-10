package com.cc01cc.p.xihe.cp.provider.repository;

import com.cc01cc.p.xihe.cp.provider.entity.ProviderConnectionAudit;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface ProviderConnectionAuditRepository extends JpaRepository<ProviderConnectionAudit, UUID> {
}
