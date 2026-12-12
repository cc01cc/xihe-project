package com.cc01cc.p.xihe.cp.chat.repository;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.QueryHints;
import java.time.Instant;
import java.util.UUID;
import com.cc01cc.p.xihe.cp.chat.entity.Message;
import java.util.List;
import java.util.stream.Stream;

public interface MessageRepository extends JpaRepository<Message, UUID> {
    boolean existsBySessionId(String sessionId);
    long countBySessionId(String sessionId);
    List<Message> findBySessionIdOrderByCreatedAtAsc(String sessionId);
    long deleteBySessionId(String sessionId);
    @QueryHints(@QueryHint(name = "org.hibernate.fetchSize", value = "200"))
    @Query("SELECT m FROM Message m WHERE m.sessionId = :sessionId"
            + " ORDER BY m.createdAt ASC, m.id ASC")
    Stream<Message> streamBySessionIdOrderByCreatedAtAsc(@Param("sessionId") String sessionId);
    @Query("SELECT m FROM Message m WHERE m.sessionId = :sessionId"
            + " ORDER BY m.createdAt DESC, m.id DESC")
    List<Message> findLatestPage(@Param("sessionId") String sessionId, Pageable pageable);
    @Query("SELECT m FROM Message m WHERE m.sessionId = :sessionId"
            + " AND (m.createdAt < :beforeCreatedAt"
            + " OR (m.createdAt = :beforeCreatedAt AND m.id < :beforeId))"
            + " ORDER BY m.createdAt DESC, m.id DESC")
    List<Message> findPageBefore(@Param("sessionId") String sessionId,
                                 @Param("beforeCreatedAt") Instant beforeCreatedAt,
                                 @Param("beforeId") UUID beforeId,
                                 Pageable pageable);
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE messages SET run_id = NULL WHERE run_id IN "
            + "(SELECT id FROM chat_runs WHERE session_id = CAST(:sessionId AS UUID))",
            nativeQuery = true)
    int clearRunReferencesToSession(@Param("sessionId") String sessionId);
}
