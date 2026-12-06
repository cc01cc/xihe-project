package com.cc01cc.p.xihe.cp.repository;

import com.cc01cc.p.xihe.cp.entity.ScratchpadNotebook;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface ScratchpadNotebookRepository extends JpaRepository<ScratchpadNotebook, UUID> {

    /** One row per owner principal; the unique constraint makes this the lookup key. */
    @Query("""
            select notebook from ScratchpadNotebook notebook
            where notebook.ownerPrincipalType = :ownerType
              and notebook.ownerPrincipalId = :ownerId
            """)
    Optional<ScratchpadNotebook> findByOwner(
            @Param("ownerType") String ownerType,
            @Param("ownerId") UUID ownerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select notebook from ScratchpadNotebook notebook
            where notebook.ownerPrincipalType = :ownerType
              and notebook.ownerPrincipalId = :ownerId
            """)
    Optional<ScratchpadNotebook> findByOwnerForUpdate(
            @Param("ownerType") String ownerType,
            @Param("ownerId") UUID ownerId);

    long countByExpiresAtLessThanEqual(Instant cutoff);

    long deleteByExpiresAtLessThanEqual(Instant cutoff);
}
