package com.cc01cc.p.xihe.cp.provider.repository;

import com.cc01cc.p.xihe.cp.provider.entity.ProviderCredentialLease;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;

public interface ProviderCredentialLeaseRepository extends JpaRepository<ProviderCredentialLease, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ProviderCredentialLease> findByLeaseHash(String leaseHash);

    /** PLAN-0605: the redeemed lease bound to a run gates the internal attachment byte channel. */
    Optional<ProviderCredentialLease> findFirstByRunIdAndRedeemedAtIsNotNullAndRevokedAtIsNullOrderByCreatedAtDesc(
            String runId);

    List<ProviderCredentialLease> findByProviderConnectionIdAndRedeemedAtIsNullAndRevokedAtIsNull(
            String providerConnectionId);
}

