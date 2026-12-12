package com.cc01cc.p.xihe.cp.context.repository;

import com.cc01cc.p.xihe.cp.context.entity.ContextEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface EventStoreRepository extends JpaRepository<ContextEvent, UUID> {
    boolean existsBySessionId(String sessionId);
    List<ContextEvent> findBySessionIdOrderBySequenceAsc(String sessionId);
    List<ContextEvent> findBySessionIdAndSequenceGreaterThanOrderBySequenceAsc(String sessionId, Long sequence);
    List<ContextEvent> findBySessionIdAndCorrelationIdAndEventTypeInOrderByCreatedAtAscIdAsc(
            String sessionId, String correlationId, Collection<String> eventTypes);
    Optional<ContextEvent> findTopBySessionIdOrderBySequenceDesc(String sessionId);
    long countBySessionId(String sessionId);
    long deleteBySessionId(String sessionId);
    @Query(value = """
            SELECT CAST(ce.payload->>'participantId' AS UUID) AS participant_id, COUNT(*) AS unread
              FROM context_events ce
              JOIN session_participant_cursors c
                ON CAST(c.participant_id AS TEXT) = ce.payload->>'participantId'
             WHERE ce.session_id = CAST(:sessionId AS UUID)
               AND ce.event_type = 'wake_dispatch'
               AND ce.payload->>'outcome' = 'notify'
               AND pg_input_is_valid(ce.payload->>'participantId', 'uuid')
               AND ce.sequence > c.last_read_event_seq
             GROUP BY CAST(ce.payload->>'participantId' AS UUID)
            """, nativeQuery = true)
    List<Object[]> countUnreadMentionsByParticipant(@Param("sessionId") String sessionId);
    List<ContextEvent> findBySessionIdAndEventTypeOrderBySequenceAsc(String sessionId, String eventType);
}
