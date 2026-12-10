package com.cc01cc.p.xihe.cp.chat.repository;


import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-2197: {@link SessionParticipantRepository#defaultToPrincipalId(UUID)} /
 * {@link SessionParticipantRepository#defaultToPrincipalIds(java.util.Collection)} are the single
 * read entry for the Session's first default-TO Agent. These cases pin the absence policy: rows
 * without the {@code to} flag, HUMAN rows, disabled rows and a row with a null principal are all
 * ignored, and absence is expressed as an empty result.
 */
class SessionParticipantRepositoryDefaultToReadTest {

    private static final UUID SESSION_ID = UUID.randomUUID();
    private static final UUID OTHER_SESSION_ID = UUID.randomUUID();

    @Test
    void resolvesTheFirstDefaultToPrincipalPerSession() {
        SessionParticipant first = participant(SESSION_ID, UUID.randomUUID(), true, null);
        SessionParticipant unflagged = participant(SESSION_ID, UUID.randomUUID(), false, null);
        SessionParticipant other = participant(OTHER_SESSION_ID, UUID.randomUUID(), true, null);
        SessionParticipantRepository repository =
                repositoryReturning(first, unflagged, other);

        Map<UUID, UUID> bySession =
                repository.defaultToPrincipalIds(List.of(SESSION_ID, OTHER_SESSION_ID));

        assertEquals(first.getPrincipalId(), bySession.get(SESSION_ID));
        assertEquals(other.getPrincipalId(), bySession.get(OTHER_SESSION_ID));
        assertEquals(2, bySession.size(), "rows without the to flag must not produce an entry");
        assertEquals(first.getPrincipalId(),
                repository.defaultToPrincipalId(SESSION_ID).orElseThrow());
    }

    @Test
    void disabledOrHumanOrNullPrincipalRowsAreTreatedAsMissing() {
        SessionParticipant disabled = participant(SESSION_ID, UUID.randomUUID(), true,
                Instant.parse("2026-12-01T00:00:00Z"));
        SessionParticipantRepository repository = repositoryReturning(disabled);

        assertTrue(repository.defaultToPrincipalId(SESSION_ID).isEmpty());
        assertFalse(repository.defaultToPrincipalIds(List.of(SESSION_ID)).containsKey(SESSION_ID));
    }

    @Test
    void unknownOrNullSessionResolvesToEmptyWithoutThrowing() {
        SessionParticipantRepository repository = repositoryReturning();

        assertTrue(repository.defaultToPrincipalId(UUID.randomUUID()).isEmpty());
        assertTrue(repository.defaultToPrincipalId(null).isEmpty());
        assertTrue(repository.defaultToPrincipalIds(List.of()).isEmpty());
    }

    private static SessionParticipantRepository repositoryReturning(SessionParticipant... rows) {
        SessionParticipantRepository repository =
                mock(SessionParticipantRepository.class, CALLS_REAL_METHODS);
        when(repository.findBySessionIdInOrderBySessionIdAscOrderIndexAsc(any()))
                .thenReturn(List.of(rows));
        return repository;
    }

    private static SessionParticipant participant(UUID sessionId, UUID principalId,
                                                  boolean defaultTo, Instant disabledAt) {
        SessionParticipant row = new SessionParticipant(sessionId,
                SessionParticipant.KIND_AGENT, principalId, SessionParticipant.ROLE_MEMBER, 10,
                SessionParticipant.WAKE_ALL_MESSAGES, SessionParticipant.RESPOND_ALWAYS);
        row.setId(UUID.randomUUID());
        row.setDeliveryDefaults(defaultTo ? new String[] {SessionParticipant.DELIVERY_TO} : null);
        row.setDisabledAt(disabledAt);
        return row;
    }
}
