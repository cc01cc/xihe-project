package com.cc01cc.p.xihe.cp.chat.service;

import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;

import com.cc01cc.p.xihe.cp.context.repository.EventStoreRepository;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.policy.GrantAuthorizationService;
import com.cc01cc.p.xihe.cp.policy.RequesterAuthority;
import com.cc01cc.p.xihe.cp.principal.repository.AgentPrincipalRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantCursorRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.scheduled.WakeScheduleProjectionService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * task-2197: the default TO set is stored on roster rows as the {@code to} delivery flag. It is
 * 0..N Agents, can be explicitly cleared, and the previous turn's selection is the next turn's
 * default. A legacy PRIMARY row without the flag is not a fallback.
 */
class SessionDefaultToTest {

    private static final UUID SESSION_ID = UUID.randomUUID();
    private static final UUID AGENT_A = UUID.randomUUID();
    private static final UUID AGENT_B = UUID.randomUUID();
    private static final UUID LEGACY_PRIMARY = UUID.randomUUID();
    /** Historical V92 role token, kept only to prove it is not a fallback. */
    private static final String LEGACY_ROLE_PRIMARY = "PRIMARY";

    private final SessionParticipantRepository participants = mock(SessionParticipantRepository.class);
    private final SessionParticipantService service = new SessionParticipantService(
            participants,
            mock(SessionParticipantCursorRepository.class),
            mock(SessionRepository.class),
            mock(AgentPrincipalRepository.class),
            mock(UserRepository.class),
            mock(WorkspaceService.class),
            mock(GrantAuthorizationService.class),
            mock(WakeScheduleProjectionService.class),
            mock(EventStoreRepository.class),
            mock(SessionReadAccess.class),
            mock(RequesterAuthority.class));

    @Test
    void resolutionReturnsOnlyEnabledAgentsCarryingTheToFlag() {
        SessionParticipant agentA = row(AGENT_A, SessionParticipant.ROLE_MEMBER, "to", "cc");
        SessionParticipant agentB = row(AGENT_B, SessionParticipant.ROLE_MEMBER, "cc");
        SessionParticipant legacyPrimary = row(LEGACY_PRIMARY, LEGACY_ROLE_PRIMARY);
        SessionParticipant disabled = row(UUID.randomUUID(), SessionParticipant.ROLE_MEMBER, "to");
        disabled.setDisabledAt(java.time.Instant.now());
        when(participants.findBySessionIdOrderByOrderIndexAsc(SESSION_ID))
                .thenReturn(List.of(agentA, agentB, legacyPrimary, disabled));

        assertEquals(List.of(agentA.getId()), service.defaultToParticipantIds(SESSION_ID));
        var responders = service.defaultToResponders(SESSION_ID);
        assertEquals(1, responders.size());
        assertEquals(agentA.getId(), responders.getFirst().participantId());
    }

    @Test
    void explicitSelectionBecomesTheNextDefaultAndExplicitClearEmptiesIt() {
        SessionParticipant agentA = row(AGENT_A, SessionParticipant.ROLE_MEMBER);
        SessionParticipant agentB = row(AGENT_B, SessionParticipant.ROLE_MEMBER, "to");
        SessionParticipant human = row(UUID.randomUUID(), SessionParticipant.ROLE_MEMBER, "to");
        human.setPrincipalKind(SessionParticipant.KIND_HUMAN);
        when(participants.findBySessionIdOrderByOrderIndexAsc(SESSION_ID))
                .thenReturn(List.of(agentA, agentB, human));

        service.replaceDefaultTo(SESSION_ID, List.of(agentA.getId()));
        assertEquals(List.of("to"), List.of(agentA.getDeliveryDefaults()));
        assertEquals(List.of(), List.of(agentB.getDeliveryDefaults()));
        assertEquals(List.of(), List.of(human.getDeliveryDefaults()));

        service.replaceDefaultTo(SESSION_ID, List.of());
        assertEquals(List.of(), List.of(agentA.getDeliveryDefaults()));
        assertEquals(List.of(), service.defaultToParticipantIds(SESSION_ID));
    }

    @Test
    void aLegacyPrimaryRowIsNotTheDefaultResponder() {
        SessionParticipant legacyPrimary = row(LEGACY_PRIMARY, LEGACY_ROLE_PRIMARY);
        SessionParticipant defaultTo = row(AGENT_A, SessionParticipant.ROLE_MEMBER, "to");
        when(participants.findBySessionIdOrderByOrderIndexAsc(SESSION_ID))
                .thenReturn(List.of(legacyPrimary, defaultTo));

        SessionParticipantService.Responder responder = service.responderFor(SESSION_ID, null);

        assertNotNull(responder);
        assertEquals(defaultTo.getId(), responder.participantId());
    }

    @Test
    void noDefaultToMeansNoResponder() {
        SessionParticipant legacyPrimary = row(LEGACY_PRIMARY, LEGACY_ROLE_PRIMARY);
        when(participants.findBySessionIdOrderByOrderIndexAsc(SESSION_ID))
                .thenReturn(List.of(legacyPrimary));

        assertNull(service.responderFor(SESSION_ID, null));
        assertEquals(List.of(), service.defaultToParticipantIds(SESSION_ID));
    }

    private static SessionParticipant row(UUID principalId, String role, String... defaults) {
        SessionParticipant row = new SessionParticipant(SESSION_ID, SessionParticipant.KIND_AGENT,
                principalId, role, 10, SessionParticipant.WAKE_MENTION,
                SessionParticipant.RESPOND_WHEN_MENTIONED);
        row.setId(UUID.randomUUID());
        row.setDeliveryDefaults(defaults.length == 0 ? null : defaults);
        return row;
    }
}
