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

    /**
     * Tool-call snapshot source for one Run. Bounded by the Run's own tool
     * events; callers must not use this as a general purpose event reader.
     */
    List<ContextEvent> findBySessionIdAndCorrelationIdAndEventTypeInOrderByCreatedAtAscIdAsc(
            String sessionId, String correlationId, Collection<String> eventTypes);

    Optional<ContextEvent> findTopBySessionIdOrderBySequenceDesc(String sessionId);

    long countBySessionId(String sessionId);

    long deleteBySessionId(String sessionId);

    /**
     * The derived unread-mention aggregate, computed <b>in PostgreSQL</b>.
     *
     * <p>Aggregating in Java instead meant loading every {@code wake_dispatch} row of the session:
     * a 1.1 KB response allocated ~74 MB of heap at 20k events — the response was small but the
     * way it was computed was wrong.</p>
     *
     * <p>Semantics match the Java path: count {@code notify} rows whose {@code sequence} is past that
     * participant's pointer, only for participants that actually have a cursor row, skipping payloads
     * whose {@code participantId} is not a UUID ({@code pg_input_is_valid} is the SQL equivalent,
     * PostgreSQL 16+).</p>
     *
     * <p><b>Dialect rule:</b> this is PostgreSQL-only syntax and MUST only run on PostgreSQL; the
     * Java path stays for the H2 lane. Any change here needs the integration test that really
     * executes it against PostgreSQL
     * ({@code SessionParticipantUnreadAggregationIntegrationTest}).</p>
     */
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

    /**
     * Every {@code wake_dispatch} row of one session, in sequence order.
     *
     * <p>Deliberately a plain derived query — the JSON interpretation lives in
     * Java, so the same code runs on PostgreSQL and on H2. Rule: a new native
     * query needs a test that really executes it on the test database's dialect;
     * a mocked repository hides the difference.
     */
    List<ContextEvent> findBySessionIdAndEventTypeOrderBySequenceAsc(String sessionId, String eventType);
}
