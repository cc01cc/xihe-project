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

    @Query("""
            select note from ScratchpadNote note
            where note.ownerPrincipalType = :ownerType
              and note.ownerPrincipalId = :ownerId
              and note.scope = 'private'
              and note.expiresAt > :now
              and (:contextWorkspaceId is null
                   or note.contextWorkspaceId = :contextWorkspaceId)
            order by note.updatedAt desc
            """)
    List<ScratchpadNote> listOwned(
            @Param("ownerType") String ownerType,
            @Param("ownerId") UUID ownerId,
            @Param("contextWorkspaceId") UUID contextWorkspaceId,
            @Param("now") Instant now);

    @Query("""
            select note from ScratchpadNote note
            where note.ownerPrincipalType = :ownerType
              and note.ownerPrincipalId = :ownerId
              and note.scope = 'private'
              and note.expiresAt <= :now
              and note.expiresAt > :recoveryCutoff
              and (:contextWorkspaceId is null
                   or note.contextWorkspaceId = :contextWorkspaceId)
            order by note.expiresAt desc
            """)
    List<ScratchpadNote> listRecoverable(
            @Param("ownerType") String ownerType,
            @Param("ownerId") UUID ownerId,
            @Param("contextWorkspaceId") UUID contextWorkspaceId,
            @Param("now") Instant now,
            @Param("recoveryCutoff") Instant recoveryCutoff);

    long countByOwnerPrincipalTypeAndOwnerPrincipalIdAndScopeAndExpiresAtAfter(
            String ownerPrincipalType, UUID ownerPrincipalId, String scope, Instant now);

    @Query(value = """
            SELECT COALESCE(SUM(octet_length(title) + octet_length(body)), 0)
            FROM scratchpad_notes
            WHERE owner_principal_type = :ownerType
              AND owner_principal_id = :ownerId
              AND scope = 'private'
              AND expires_at > :recoveryCutoff
            """, nativeQuery = true)
    long sumPayloadBytes(
            @Param("ownerType") String ownerType,
            @Param("ownerId") UUID ownerId,
            @Param("recoveryCutoff") Instant recoveryCutoff);

    @Query("""
            select note from ScratchpadNote note
            where note.id = :id
              and note.ownerPrincipalType = :ownerType
              and note.ownerPrincipalId = :ownerId
              and note.scope = 'private'
              and note.expiresAt > :now
            """)
    Optional<ScratchpadNote> findOwned(
            @Param("id") UUID id,
            @Param("ownerType") String ownerType,
            @Param("ownerId") UUID ownerId,
            @Param("now") Instant now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select note from ScratchpadNote note
            where note.id = :id
              and note.ownerPrincipalType = :ownerType
              and note.ownerPrincipalId = :ownerId
              and note.scope = 'private'
              and note.expiresAt > :now
              and (:contextWorkspaceId is null
                   or note.contextWorkspaceId = :contextWorkspaceId)
            """)
    Optional<ScratchpadNote> findOwnedForUpdate(
            @Param("id") UUID id,
            @Param("ownerType") String ownerType,
            @Param("ownerId") UUID ownerId,
            @Param("contextWorkspaceId") UUID contextWorkspaceId,
            @Param("now") Instant now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select note from ScratchpadNote note
            where note.id = :id
              and note.ownerPrincipalType = :ownerType
              and note.ownerPrincipalId = :ownerId
              and note.scope = 'private'
              and note.expiresAt <= :now
              and note.expiresAt > :recoveryCutoff
            """)
    Optional<ScratchpadNote> findOwnedForRecoveryForUpdate(
            @Param("id") UUID id,
            @Param("ownerType") String ownerType,
            @Param("ownerId") UUID ownerId,
            @Param("now") Instant now,
            @Param("recoveryCutoff") Instant recoveryCutoff);

    @Query("""
            select note from ScratchpadNote note
            where note.ownerPrincipalType = :ownerType
              and note.ownerPrincipalId = :ownerId
              and note.scope = 'private'
              and note.expiresAt > :now
              and (:contextWorkspaceId is null
                   or note.contextWorkspaceId = :contextWorkspaceId)
              and (lower(note.title) like lower(concat('%', :query, '%'))
                   or lower(note.body) like lower(concat('%', :query, '%')))
            order by note.updatedAt desc
            """)
    List<ScratchpadNote> searchOwned(
            @Param("ownerType") String ownerType,
            @Param("ownerId") UUID ownerId,
            @Param("contextWorkspaceId") UUID contextWorkspaceId,
            @Param("now") Instant now,
            @Param("query") String query,
            org.springframework.data.domain.Pageable pageable);

    @Query("""
            select note from ScratchpadNote note
            where note.ownerPrincipalType = :ownerType
              and note.ownerPrincipalId = :ownerId
              and note.scope = 'private'
              and note.expiresAt <= :now
              and note.expiresAt > :recoveryCutoff
              and (:contextWorkspaceId is null
                   or note.contextWorkspaceId = :contextWorkspaceId)
              and (lower(note.title) like lower(concat('%', :query, '%'))
                   or lower(note.body) like lower(concat('%', :query, '%')))
            order by note.expiresAt desc
            """)
    List<ScratchpadNote> searchRecoverable(
            @Param("ownerType") String ownerType,
            @Param("ownerId") UUID ownerId,
            @Param("contextWorkspaceId") UUID contextWorkspaceId,
            @Param("now") Instant now,
            @Param("recoveryCutoff") Instant recoveryCutoff,
            @Param("query") String query,
            org.springframework.data.domain.Pageable pageable);

    long countByExpiresAtLessThanEqual(Instant cutoff);

    long deleteByExpiresAtLessThanEqual(Instant now);
}
