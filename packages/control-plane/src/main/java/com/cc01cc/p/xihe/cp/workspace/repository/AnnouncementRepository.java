package com.cc01cc.p.xihe.cp.workspace.repository;

import com.cc01cc.p.xihe.cp.workspace.entity.Announcement;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * task-1651: visibility is evaluated in one SQL predicate so the global search cannot drift from
 * the single-announcement read. A private row is visible to its author or a mentioned user; a
 * workspace row requires a {@code user} binding on that workspace; an instance row is visible to
 * every authenticated subject. Non-visible rows are indistinguishable from missing rows.
 */
public interface AnnouncementRepository extends JpaRepository<Announcement, UUID> {

    @Query(value = """
            SELECT a.*
            FROM announcements a
            WHERE (CAST(:channel AS text) IS NULL OR a.channel = CAST(:channel AS text))
              AND (
                    a.visibility = 'instance'
                    OR (a.visibility = 'workspace' AND EXISTS (
                        SELECT 1
                        FROM grant_preset_bindings b
                        WHERE b.subject_type = 'user'
                          AND b.subject_id = :userId
                          AND b.scope_type = 'workspace'
                          AND b.scope_id = a.workspace_id))
                    OR (a.visibility = 'private' AND (
                        a.author_id = :userId
                        OR jsonb_exists(a.mentions, CAST(:userIdText AS text))))
                  )
            ORDER BY a.created_at DESC, a.id DESC
            LIMIT :limit
            """, nativeQuery = true)
    List<Announcement> findVisibleTo(@Param("userId") UUID userId,
                                     @Param("userIdText") String userIdText,
                                     @Param("channel") String channel,
                                     @Param("limit") int limit);

    @Query(value = """
            SELECT a.*
            FROM announcements a
            WHERE a.id = :id
              AND (
                    a.visibility = 'instance'
                    OR (a.visibility = 'workspace' AND EXISTS (
                        SELECT 1
                        FROM grant_preset_bindings b
                        WHERE b.subject_type = 'user'
                          AND b.subject_id = :userId
                          AND b.scope_type = 'workspace'
                          AND b.scope_id = a.workspace_id))
                    OR (a.visibility = 'private' AND (
                        a.author_id = :userId
                        OR jsonb_exists(a.mentions, CAST(:userIdText AS text))))
                  )
            """, nativeQuery = true)
    Optional<Announcement> findVisibleById(@Param("id") UUID id,
                                           @Param("userId") UUID userId,
                                           @Param("userIdText") String userIdText);
}
