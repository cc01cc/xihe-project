package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import com.cc01cc.p.xihe.cp.chat.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantCursorRepository;
import com.cc01cc.p.xihe.cp.chat.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.auth.repository.UserRepository;
import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.chat.service.SessionPermissionResolver;
import com.cc01cc.p.xihe.cp.chat.service.SessionParticipantDeliveryDefaults;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkspaceSessionDefaultRosterTest {
    @Test
    void inheritsSevenMembersAndOnlyConfiguredAgentTargets() {
        assertRoster(true);
    }

    @Test
    void emptyDefaultToRemainsEmpty() {
        assertRoster(false);
    }

    @Test
    void emptyRosterCreatesNoParticipants() {
        ConfigService config = mock(ConfigService.class);
        SessionParticipantRepository participants = mock(SessionParticipantRepository.class);
        UUID user = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        Session session = new Session(workspace.toString(), user.toString(), "test");
        session.setId(UUID.randomUUID());
        when(config.resolve(anyString(), anyString(), any(), any())).thenReturn("[]");
        WorkspaceSessionDefaultRoster roster = new WorkspaceSessionDefaultRoster(config, participants,
                mock(SessionParticipantCursorRepository.class), mock(UserRepository.class),
                mock(WorkspaceMembershipService.class), mock(AgentPrincipalService.class),
                mock(SessionPermissionResolver.class));
        assertEquals(List.of(), roster.seed(session, user.toString()));
        org.mockito.Mockito.verify(participants, org.mockito.Mockito.never())
                .save(any(SessionParticipant.class));
    }

    /**
     * 6ad108742 changed the guard rule: the read-only default is still MUTED, but an entry that
     * spells an explicit respondPolicy is allowed to un-mute the guard deliberately. Keeping both
     * halves here pins the default and the override, so neither can drift silently.
     */
    @Test
    void explicitRespondPolicyUnmutesAGuard() {
        ConfigService config = mock(ConfigService.class);
        SessionParticipantRepository participants = mock(SessionParticipantRepository.class);
        List<SessionParticipant> rows = new ArrayList<>();
        when(participants.save(any(SessionParticipant.class))).thenAnswer(invocation -> {
            SessionParticipant row = invocation.getArgument(0);
            rows.add(row);
            return row;
        });
        UUID user = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        Session session = new Session(workspace.toString(), user.toString(), "test");
        session.setId(UUID.randomUUID());
        String entry = "{\"principalKind\":\"AGENT\",\"principalId\":\"" + UUID.randomUUID()
                + "\",\"role\":\"GUARD\",\"respondPolicy\":\"ALWAYS\""
                + ",\"deliveryDefaults\":[\"to\"]}";
        when(config.resolve(anyString(), anyString(), any(), any()))
                .thenReturn("[" + entry + "]");
        WorkspaceSessionDefaultRoster roster = new WorkspaceSessionDefaultRoster(config, participants,
                mock(SessionParticipantCursorRepository.class), mock(UserRepository.class),
                mock(WorkspaceMembershipService.class), mock(AgentPrincipalService.class),
                mock(SessionPermissionResolver.class));

        assertEquals(1, roster.seed(session, user.toString()).size());
        SessionParticipant row = rows.getFirst();
        assertEquals(SessionParticipant.RESPOND_ALWAYS, row.getRespondPolicy());
        assertFalse(row.hasDefaultTo(), "a GUARD never gets a default TO");
    }

    private void assertRoster(boolean withTargets) {
        ConfigService config = mock(ConfigService.class);
        SessionParticipantRepository participants = mock(SessionParticipantRepository.class);
        List<SessionParticipant> rows = new ArrayList<>();
        when(participants.save(any(SessionParticipant.class))).thenAnswer(invocation -> {
            SessionParticipant row = invocation.getArgument(0);
            rows.add(row);
            return row;
        });
        UUID user = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        Session session = new Session(workspace.toString(), user.toString(), "test");
        session.setId(UUID.randomUUID());
        List<String> entries = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            boolean guard = i >= 3;
            String defaults = (guard || withTargets && i == 0) ? "[\"to\"]" : "[]";
            String respond = guard ? "" : ",\"respondPolicy\":\"WHEN_MENTIONED\"";
            entries.add("{\"principalKind\":\"AGENT\",\"principalId\":\"" + UUID.randomUUID()
                    + "\",\"role\":\"" + (guard ? "GUARD" : "MEMBER")
                    + "\"" + respond + ",\"deliveryDefaults\":" + defaults + "}");
        }
        when(config.resolve(anyString(), anyString(), any(), any()))
                .thenReturn("[" + String.join(",", entries) + "]");
        WorkspaceSessionDefaultRoster roster = new WorkspaceSessionDefaultRoster(config, participants,
                mock(SessionParticipantCursorRepository.class), mock(UserRepository.class),
                mock(WorkspaceMembershipService.class), mock(AgentPrincipalService.class),
                mock(SessionPermissionResolver.class));

        assertEquals(7, roster.seed(session, user.toString()).size());
        assertEquals(withTargets ? 1 : 0, rows.stream().filter(SessionParticipant::hasDefaultTo).count());
        assertEquals(withTargets ? List.of("to") : List.of(),
                SessionParticipantDeliveryDefaults.viewOf(rows.getFirst().getDeliveryDefaults()));
        rows.stream().filter(row -> SessionParticipant.ROLE_GUARD.equals(row.getRole())).forEach(row -> {
            assertEquals(SessionParticipant.RESPOND_MUTED, row.getRespondPolicy());
            assertFalse(row.hasDefaultTo());
        });
    }
}
