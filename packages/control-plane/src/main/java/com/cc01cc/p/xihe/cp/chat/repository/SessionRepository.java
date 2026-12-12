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
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Session s where s.id = :id")
    Optional<Session> findByIdForUpdate(@Param("id") UUID id);
    List<Session> findBySpawnedFromRunIdAndKind(UUID spawnedFromRunId, String kind);
    List<Session> findBySpawnedFromSessionIdAndKind(UUID spawnedFromSessionId, String kind);
    List<Session> findByConversationThreadIdOrderByCreatedAtAsc(UUID conversationThreadId);
}
