package com.cc01cc.p.xihe.cp.chat.repository;

import com.cc01cc.p.xihe.cp.chat.entity.Session;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface SessionRepository extends JpaRepository<Session, UUID> {
    List<Session> findByUserIdAndArchivedFalseOrderByCreatedAtDesc(String userId);
    List<Session> findByWorkspaceIdAndArchivedFalseOrderByCreatedAtDesc(String workspaceId);
    List<Session> findByWorkspaceIdAndUserIdAndArchivedFalseOrderByCreatedAtDesc(
            String workspaceId, String userId);

    /**
     * The read-face list — owned sessions plus sessions where the caller is an
     * enabled HUMAN participant. Managers are deliberately absent (D1b: no content read), and the
     * roster guard remains the only manager-facing read.
     */
    @Query("""
            select s from Session s
             where s.workspaceId = :workspaceId
               and s.archived = false
               and (s.userId = :userId
                    or exists (select p.id from SessionParticipant p
                                where p.sessionId = s.id
                                  and p.principalKind = 'HUMAN'
                                  and p.principalId = :actorId
                                  and p.disabledAt is null))
             order by s.createdAt desc
            """)
    List<Session> findReadableByWorkspaceIdAndActor(@Param("workspaceId") String workspaceId,
                                                    @Param("userId") String userId,
                                                    @Param("actorId") UUID actorId);

    /**
     * The workspace-less read face. Same visibility rule as
     * {@link #findReadableByWorkspaceIdAndActor} (owner OR enabled HUMAN participant, managers
     * absent, archived excluded) with the workspace predicate replaced by {@code workspaceId is null}.
     * Serves the partial index idx_sessions_user_active_no_workspace
     * (user_id, archived, created_at DESC) WHERE workspace_id IS NULL — the plain composite index
     * cannot serve NULL rows.
     */
    @Query("""
            select s from Session s
             where s.workspaceId is null
               and s.archived = false
               and (s.userId = :userId
                    or exists (select p.id from SessionParticipant p
                                where p.sessionId = s.id
                                  and p.principalKind = 'HUMAN'
                                  and p.principalId = :actorId
                                  and p.disabledAt is null))
             order by s.createdAt desc
            """)
    List<Session> findReadableWorkspacelessByActor(@Param("userId") String userId,
                                                   @Param("actorId") UUID actorId);
    Optional<Session> findByIdAndUserIdAndWorkspaceIdAndArchivedFalse(
            UUID id, String userId, String workspaceId);

    /**
     * Pessimistic lock used to serialize per-Session
     * context_events sequence allocation while allowing other Sessions to proceed.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Session s where s.id = :id")
    Optional<Session> findByIdForUpdate(@Param("id") UUID id);

    /**
     * 停止传播的派生边查询。调用方必须固定 kind=spawn——
     * fork Session 不入传播链（design #5/#14），由谓词而不是调用点约定保证。
     */
    List<Session> findBySpawnedFromRunIdAndKind(UUID spawnedFromRunId, String kind);

    List<Session> findBySpawnedFromSessionIdAndKind(UUID spawnedFromSessionId, String kind);

    /** The thread's sessions, oldest first (bounded by the caller's page). */
    List<Session> findByConversationThreadIdOrderByCreatedAtAsc(UUID conversationThreadId);
}
