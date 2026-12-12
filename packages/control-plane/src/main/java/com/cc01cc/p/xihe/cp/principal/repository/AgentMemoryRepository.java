package com.cc01cc.p.xihe.cp.principal.repository;

import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AgentMemoryRepository extends JpaRepository<AgentMemory, UUID> {
    Optional<AgentMemory> findByOwnerKindAndPrincipalIdAndContentSha256AndDeletedAtIsNull(
            String ownerKind, UUID principalId, String contentSha256);
    boolean existsByOwnerKindAndPrincipalIdAndSourceRefAndDeletedAtIsNull(
            String ownerKind, UUID principalId, String sourceRef);
    List<AgentMemory> findByOwnerKindAndPrincipalIdAndLifecycleStateAndDeletedAtIsNullOrderByPinnedDescUpdatedAtDesc(
            String ownerKind, UUID principalId, String lifecycleState);
    List<AgentMemory> findByLifecycleStateInAndDeletedAtIsNull(List<String> lifecycleStates);
    @Query("""
            SELECT memory FROM AgentMemory memory
            WHERE memory.ownerKind = :ownerKind
              AND memory.principalId = :principalId
              AND memory.lifecycleState = :lifecycleState
              AND memory.deletedAt IS NULL
              AND memory.injectable = true
              AND (memory.validFrom IS NULL OR memory.validFrom <= :now)
              AND (memory.validTo IS NULL OR memory.validTo > :now)
              AND (memory.expiresAt IS NULL OR memory.expiresAt > :now)
            ORDER BY memory.pinned DESC, memory.updatedAt DESC
            """)
    List<AgentMemory> findInjectableAgentMemories(
            @Param("ownerKind") String ownerKind,
            @Param("principalId") UUID principalId,
            @Param("lifecycleState") String lifecycleState,
            @Param("now") Instant now);
    @Query("""
            SELECT memory FROM AgentMemory memory
            WHERE memory.ownerKind = :ownerKind
              AND memory.userId = :userId
              AND memory.lifecycleState = :lifecycleState
              AND memory.deletedAt IS NULL
              AND memory.injectable = true
              AND (memory.validFrom IS NULL OR memory.validFrom <= :now)
              AND (memory.validTo IS NULL OR memory.validTo > :now)
              AND (memory.expiresAt IS NULL OR memory.expiresAt > :now)
            ORDER BY memory.pinned DESC, memory.updatedAt DESC
            """)
    List<AgentMemory> findInjectableUserMemories(
            @Param("ownerKind") String ownerKind,
            @Param("userId") UUID userId,
            @Param("lifecycleState") String lifecycleState,
            @Param("now") Instant now);
    @Query("""
            SELECT memory FROM AgentMemory memory
            WHERE memory.ownerKind = :ownerKind
              AND memory.principalId = :principalId
              AND memory.subjectUserId = :subjectUserId
              AND memory.lifecycleState = :lifecycleState
              AND memory.deletedAt IS NULL
              AND memory.injectable = true
              AND (memory.validFrom IS NULL OR memory.validFrom <= :now)
              AND (memory.validTo IS NULL OR memory.validTo > :now)
              AND (memory.expiresAt IS NULL OR memory.expiresAt > :now)
            ORDER BY memory.pinned DESC, memory.updatedAt DESC
            """)
    List<AgentMemory> findInjectableAgentUserMemories(
            @Param("ownerKind") String ownerKind,
            @Param("principalId") UUID principalId,
            @Param("subjectUserId") UUID subjectUserId,
            @Param("lifecycleState") String lifecycleState,
            @Param("now") Instant now);
    List<AgentMemory> findByOwnerKindAndPrincipalIdAndLifecycleStateOrderByPinnedDescUpdatedAtDesc(
            String ownerKind, UUID principalId, String lifecycleState);
    Optional<AgentMemory> findByIdAndOwnerKindAndPrincipalIdAndDeletedAtIsNull(
            UUID id, String ownerKind, UUID principalId);
}
