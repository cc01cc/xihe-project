package com.cc01cc.p.xihe.cp.chat.repository;

import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public interface SessionParticipantRepository extends JpaRepository<SessionParticipant, UUID> {

    List<SessionParticipant> findBySessionIdOrderByOrderIndexAsc(UUID sessionId);

    /** task-2197: batched roster read for the Session list's default-TO projection. */
    List<SessionParticipant> findBySessionIdInOrderBySessionIdAscOrderIndexAsc(Collection<UUID> sessionIds);

    Optional<SessionParticipant> findByIdAndSessionId(UUID id, UUID sessionId);

    boolean existsBySessionIdAndPrincipalKindAndPrincipalId(UUID sessionId, String principalKind,
                                                            UUID principalId);

    boolean existsBySessionIdAndRole(UUID sessionId, String role);

    /** R4: the next participant sits at MAX(order_index) + 10; 0 (no rows) means the first is 10. */
    @Query("select coalesce(max(p.orderIndex), 0) from SessionParticipant p where p.sessionId = :sessionId")
    Integer maxOrderIndex(@Param("sessionId") UUID sessionId);

    /** Visibility: an invited HUMAN participant may read the session list (D23-08). */
    boolean existsBySessionIdAndPrincipalKindAndPrincipalIdAndDisabledAtIsNull(UUID sessionId,
                                                                              String principalKind,
                                                                              UUID principalId);

    /**
     * PLAN-0669 D2: the participant row for a (session, principal) pair — the write side resolves a
     * Message's durable attribution through it. Empty when no row exists (never invent one).
     */
    Optional<SessionParticipant> findFirstBySessionIdAndPrincipalId(UUID sessionId, UUID principalId);

    /**
     * task-134 (D-1785): the attribution read behind the workspace-level "delegated child sessions"
     * face — every roster row in one (kind, role) held by one principal.
     *
     * <p>Served by {@code idx_session_participants_principal (principal_kind, principal_id)}
     * (V92:99), so the face starts from the principal instead of scanning the workspace's sessions.
     * The caller still filters workspace/kind/archived on the loaded sessions: the index has no
     * workspace dimension, and a principal's rows number far less than the workspace's sessions.</p>
     */
    List<SessionParticipant> findByPrincipalKindAndPrincipalIdAndRole(String principalKind,
                                                                     UUID principalId, String role);

    /** D-2002: disable has to stop every session row of an Agent, not only its primary roster row. */
    List<SessionParticipant> findByPrincipalKindAndPrincipalId(String principalKind, UUID principalId);

    /**
     * task-134: batched "is this caller an invited HUMAN participant" — the read-visibility arm that
     * is <b>not</b> the count (PLAN-0668 D1b: the count face and the content face must not share one
     * decision, so content is projected per row from this set while the cohort stays complete).
     */
    List<SessionParticipant> findBySessionIdInAndPrincipalKindAndPrincipalIdAndDisabledAtIsNull(
            Collection<UUID> sessionIds, String principalKind, UUID principalId);

    /**
     * task-2197: sessionId → first enabled AGENT default-TO participant id. Sessions without a
     * default target are absent from the map (the selection is legitimately 0..N).
     */
    default Map<UUID, UUID> defaultToPrincipalIds(Collection<UUID> sessionIds) {
        if (sessionIds == null || sessionIds.isEmpty()) {
            return Map.of();
        }
        List<SessionParticipant> rows = findBySessionIdInOrderBySessionIdAscOrderIndexAsc(sessionIds);
        Map<UUID, UUID> bySessionId = new HashMap<>();
        for (SessionParticipant row : rows) {
            if (SessionParticipant.KIND_AGENT.equals(row.getPrincipalKind())
                    && row.getDisabledAt() == null
                    && row.hasDefaultTo()) {
                bySessionId.putIfAbsent(row.getSessionId(), row.getPrincipalId());
            }
        }
        return bySessionId;
    }

    /** task-2197: the first enabled AGENT default-TO participant id of one Session. */
    default Optional<UUID> defaultToPrincipalId(UUID sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(defaultToPrincipalIds(List.of(sessionId)).get(sessionId));
    }
}
