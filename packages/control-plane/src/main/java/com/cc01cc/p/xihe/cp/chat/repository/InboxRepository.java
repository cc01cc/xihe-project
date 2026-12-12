package com.cc01cc.p.xihe.cp.chat.repository;

import com.cc01cc.p.xihe.cp.chat.entity.Inbox;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import java.util.UUID;
import java.util.List;

public interface InboxRepository extends Repository<Inbox, UUID> {
    List<Inbox> findByToSessionIdAndTypeOrderByCreatedAtAscIdAsc(String toSessionId, String type);
    @Modifying
    @Query(value = """
            INSERT INTO inbox (id, to_session_id, type, ref, payload_pointer, created_at, injected_run_id)
            VALUES (:id, :toSessionId, 'child_terminal', :ref, CAST(:payloadPointer AS jsonb), NOW(), NULL)
            ON CONFLICT (to_session_id, type, ref)
            DO UPDATE SET payload_pointer = EXCLUDED.payload_pointer
            """, nativeQuery = true)
    int upsertChildTerminal(@Param("id") UUID id,
                            @Param("toSessionId") UUID toSessionId,
                            @Param("ref") UUID ref,
                            @Param("payloadPointer") String payloadPointer);
    @Modifying
    @Query(value = """
            UPDATE inbox
            SET injected_run_id = :runId
            WHERE to_session_id = :sessionId
              AND type = 'child_terminal'
              AND injected_run_id IS NULL
            """, nativeQuery = true)
    int claimPendingForRun(@Param("sessionId") UUID sessionId, @Param("runId") UUID runId);
}
