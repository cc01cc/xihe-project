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
    List<SessionParticipant> findBySessionIdInOrderBySessionIdAscOrderIndexAsc(Collection<UUID> sessionIds);
    Optional<SessionParticipant> findByIdAndSessionId(UUID id, UUID sessionId);
    boolean existsBySessionIdAndPrincipalKindAndPrincipalId(UUID sessionId, String principalKind,
                                                            UUID principalId);
    boolean existsBySessionIdAndRole(UUID sessionId, String role);
    @Query("select coalesce(max(p.orderIndex), 0) from SessionParticipant p where p.sessionId = :sessionId")
    Integer maxOrderIndex(@Param("sessionId") UUID sessionId);
    boolean existsBySessionIdAndPrincipalKindAndPrincipalIdAndDisabledAtIsNull(UUID sessionId,
                                                                              String principalKind,
                                                                              UUID principalId);
    Optional<SessionParticipant> findFirstBySessionIdAndPrincipalId(UUID sessionId, UUID principalId);
    List<SessionParticipant> findByPrincipalKindAndPrincipalIdAndRole(String principalKind,
                                                                     UUID principalId, String role);
    List<SessionParticipant> findByPrincipalKindAndPrincipalId(String principalKind, UUID principalId);
    List<SessionParticipant> findBySessionIdInAndPrincipalKindAndPrincipalIdAndDisabledAtIsNull(
            Collection<UUID> sessionIds, String principalKind, UUID principalId);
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
    default Optional<UUID> defaultToPrincipalId(UUID sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(defaultToPrincipalIds(List.of(sessionId)).get(sessionId));
    }
}
