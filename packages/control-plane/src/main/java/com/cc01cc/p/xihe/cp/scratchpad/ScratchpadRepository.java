package com.cc01cc.p.xihe.cp.scratchpad;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ScratchpadRepository extends JpaRepository<ScratchpadNote, UUID> {

    List<ScratchpadNote> findByOwnerPrincipalTypeAndOwnerPrincipalIdAndWorkspaceIdAndScopeAndExpiresAtAfterOrderByUpdatedAtDesc(
            String ownerPrincipalType, UUID ownerPrincipalId, UUID workspaceId, String scope, Instant now);

    long countByOwnerPrincipalTypeAndOwnerPrincipalIdAndScopeAndExpiresAtAfter(
            String ownerPrincipalType, UUID ownerPrincipalId, String scope, Instant now);

    Optional<ScratchpadNote> findByIdAndOwnerPrincipalTypeAndOwnerPrincipalIdAndWorkspaceIdAndScopeAndExpiresAtAfter(
            UUID id, String ownerPrincipalType, UUID ownerPrincipalId, UUID workspaceId, String scope, Instant now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select note from ScratchpadNote note
            where note.id = :id
              and note.ownerPrincipalType = :ownerType
              and note.ownerPrincipalId = :ownerId
              and note.workspaceId = :workspaceId
              and note.scope = 'private'
              and note.expiresAt > :now
            """)
    Optional<ScratchpadNote> findOwnedForUpdate(
            @Param("id") UUID id,
            @Param("ownerType") String ownerType,
            @Param("ownerId") UUID ownerId,
            @Param("workspaceId") UUID workspaceId,
            @Param("now") Instant now);

    @Query("""
            select note from ScratchpadNote note
            where note.ownerPrincipalType = :ownerType
              and note.ownerPrincipalId = :ownerId
              and note.workspaceId = :workspaceId
              and note.scope = 'private'
              and note.expiresAt > :now
              and (lower(note.title) like lower(concat('%', :query, '%'))
                   or lower(note.body) like lower(concat('%', :query, '%')))
            order by note.updatedAt desc
            """)
    List<ScratchpadNote> searchOwned(
            @Param("ownerType") String ownerType,
            @Param("ownerId") UUID ownerId,
            @Param("workspaceId") UUID workspaceId,
            @Param("now") Instant now,
            @Param("query") String query,
            org.springframework.data.domain.Pageable pageable);

    long deleteByExpiresAtLessThanEqual(Instant now);
}
