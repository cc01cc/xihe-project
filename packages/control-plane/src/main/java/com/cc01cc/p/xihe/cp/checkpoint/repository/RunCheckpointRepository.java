package com.cc01cc.p.xihe.cp.checkpoint.repository;

import com.cc01cc.p.xihe.cp.checkpoint.entity.RunCheckpoint;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RunCheckpointRepository extends JpaRepository<RunCheckpoint, UUID> {
    List<RunCheckpoint> findBySourceRunIdAndWorkspaceId(String sourceRunId, String workspaceId);
    Optional<RunCheckpoint> findBySourceRunIdAndWorkspaceIdAndRootId(
            String sourceRunId, String workspaceId, String rootId);
    Optional<RunCheckpoint> findByWorkspaceIdAndSliceRef(String workspaceId, String sliceRef);
    List<RunCheckpoint> findByWorkspaceIdAndStateNotOrderByCapturedAtDesc(
            String workspaceId, String state);
    @Modifying
    @Transactional
    @Query("update RunCheckpoint c set c.revertState = :revertState, c.revertRef = :revertRef, "
            + "c.revertSummary = :revertSummary, c.revertedAt = :revertedAt, "
            + "c.revertAttemptCount = c.revertAttemptCount + 1, c.updatedAt = :revertedAt "
            + "where c.id = :id and c.state in ('captured', 'abnormal-captured')")
    int markReverted(
            @Param("id") UUID id,
            @Param("revertState") String revertState,
            @Param("revertRef") String revertRef,
            @Param("revertSummary") String revertSummary,
            @Param("revertedAt") Instant revertedAt);
    @Modifying
    @Transactional
    @Query("update RunCheckpoint c set c.state = 'expired', c.updatedAt = :expiredAt "
            + "where c.id = :id and c.state in ('captured', 'abnormal-captured')")
    int markExpired(@Param("id") UUID id, @Param("expiredAt") Instant expiredAt);
    long countByWorkspaceId(String workspaceId);
    @Query("select count(c) from RunCheckpoint c where c.workspaceId = :workspaceId "
            + "and c.sliceRef is not null")
    long countSliceRefs(@Param("workspaceId") String workspaceId);
    @Query("select distinct c.rootId from RunCheckpoint c "
            + "where c.workspaceId = :workspaceId and c.rootId is not null and c.rootId <> ''")
    List<String> findDistinctRootIdsByWorkspaceId(@Param("workspaceId") String workspaceId);
    @Modifying
    @Transactional
    @Query("delete from RunCheckpoint c where c.workspaceId = :workspaceId")
    int deleteByWorkspaceId(@Param("workspaceId") String workspaceId);
}
