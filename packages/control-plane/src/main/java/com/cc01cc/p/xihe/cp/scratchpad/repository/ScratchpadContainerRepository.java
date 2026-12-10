package com.cc01cc.p.xihe.cp.scratchpad.repository;

import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadContainer;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface ScratchpadContainerRepository extends JpaRepository<ScratchpadContainer, UUID> {

    @Query("""
            select container from ScratchpadContainer container
            where container.ownerPrincipalType = :ownerType
              and container.ownerPrincipalId = :ownerId
            """)
    Optional<ScratchpadContainer> findByOwner(
            @Param("ownerType") String ownerType,
            @Param("ownerId") UUID ownerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select container from ScratchpadContainer container
            where container.ownerPrincipalType = :ownerType
              and container.ownerPrincipalId = :ownerId
            """)
    Optional<ScratchpadContainer> findByOwnerForUpdate(
            @Param("ownerType") String ownerType,
            @Param("ownerId") UUID ownerId);
}
