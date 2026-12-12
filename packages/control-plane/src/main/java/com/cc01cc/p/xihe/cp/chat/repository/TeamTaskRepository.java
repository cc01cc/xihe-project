package com.cc01cc.p.xihe.cp.chat.repository;

import com.cc01cc.p.xihe.cp.chat.entity.TeamTask;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TeamTaskRepository extends JpaRepository<TeamTask, UUID> {
    List<TeamTask> findByTeamRootSessionIdOrderByTaskNo(String teamRootSessionId);
    Optional<TeamTask> findByIdAndTeamRootSessionId(UUID id, String teamRootSessionId);
    long countByTeamRootSessionId(String teamRootSessionId);
    @Modifying(clearAutomatically = true)
    @Query("UPDATE TeamTask t SET t.status = :toStatus, t.revision = t.revision + 1, "
            + "t.updatedAt = :now "
            + "WHERE t.id = :id AND t.revision = :expectedRevision")
    int casUpdateStatus(@Param("id") UUID id,
                        @Param("expectedRevision") long expectedRevision,
                        @Param("toStatus") String toStatus,
                        @Param("now") java.time.Instant now);
    @Modifying(clearAutomatically = true)
    @Query("UPDATE TeamTask t SET t.ownerSessionId = :ownerSessionId, t.ownerName = :ownerName, "
            + "t.revision = t.revision + 1, t.updatedAt = :now "
            + "WHERE t.id = :id AND t.revision = :expectedRevision AND t.ownerSessionId IS NULL")
    int casClaim(@Param("id") UUID id,
                 @Param("expectedRevision") long expectedRevision,
                 @Param("ownerSessionId") String ownerSessionId,
                 @Param("ownerName") String ownerName,
                 @Param("now") java.time.Instant now);
    @Modifying(clearAutomatically = true)
    @Query("UPDATE TeamTask t SET t.ownerSessionId = :ownerSessionId, t.ownerName = :ownerName, "
            + "t.revision = t.revision + 1, t.updatedAt = :now "
            + "WHERE t.id = :id AND t.revision = :expectedRevision")
    int casReassign(@Param("id") UUID id,
                    @Param("expectedRevision") long expectedRevision,
                    @Param("ownerSessionId") String ownerSessionId,
                    @Param("ownerName") String ownerName,
                    @Param("now") java.time.Instant now);
    @Modifying(clearAutomatically = true)
    @Query("UPDATE TeamTask t SET "
            + "t.subject = COALESCE(:subject, t.subject), "
            + "t.description = COALESCE(:description, t.description), "
            + "t.blockedBy = COALESCE(:blockedBy, t.blockedBy), "
            + "t.writeScopes = COALESCE(:writeScopes, t.writeScopes), "
            + "t.revision = t.revision + 1, t.updatedAt = :now "
            + "WHERE t.id = :id AND t.revision = :expectedRevision")
    int casUpdateDetails(@Param("id") UUID id,
                         @Param("expectedRevision") long expectedRevision,
                         @Param("subject") String subject,
                         @Param("description") String description,
                         @Param("blockedBy") tools.jackson.databind.JsonNode blockedBy,
                         @Param("writeScopes") tools.jackson.databind.JsonNode writeScopes,
                         @Param("now") java.time.Instant now);
}
