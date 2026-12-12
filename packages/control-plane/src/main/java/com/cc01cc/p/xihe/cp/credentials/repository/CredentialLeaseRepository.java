package com.cc01cc.p.xihe.cp.credentials.repository;

import com.cc01cc.p.xihe.cp.credentials.entity.CredentialLease;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface CredentialLeaseRepository extends JpaRepository<CredentialLease, UUID> {
    Optional<CredentialLease> findByLeaseHash(String leaseHash);
    @Modifying(clearAutomatically = true)
    @Transactional
    @Query("update CredentialLease l set l.redeemedAt = :now "
            + "where l.id = :id and l.redeemedAt is null and l.expiresAt > :now")
    int consumeIfValid(@Param("id") UUID id, @Param("now") Instant now);
}
