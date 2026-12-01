package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.entity.Session;
import com.cc01cc.p.xihe.cp.entity.SessionParticipant;
import com.cc01cc.p.xihe.cp.policy.GrantPrincipalPathResolver;
import com.cc01cc.p.xihe.cp.repository.SessionParticipantRepository;
import com.cc01cc.p.xihe.cp.repository.WorkspaceAgentRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** task-1688: a Run records every member's sessionPermission at admission. */
class RunConfigFreezeSessionPermissionTest {

    @Test
    void permissionSnapshotCarriesEveryMembersSessionPermission() throws Exception {
        UUID sessionId = UUID.randomUUID();
        String workspaceId = UUID.randomUUID().toString();
        String userId = UUID.randomUUID().toString();
        Session session = new Session(workspaceId, UUID.randomUUID().toString(), "frozen");
        session.setId(sessionId);

        SessionParticipant inherited = new SessionParticipant(sessionId, "HUMAN",
                UUID.randomUUID(), "OWNER", 1, "MENTION", "WHEN_MENTIONED");
        SessionParticipant narrowed = new SessionParticipant(sessionId, "AGENT",
                UUID.randomUUID(), "PRIMARY", 10, "ALL_MESSAGES", "ALWAYS");
        narrowed.setSessionPermission(new String[] {
                "{\"actionClass\":\"action:read\",\"resource\":\"*\"}"
        });

        SessionParticipantRepository participants = mock(SessionParticipantRepository.class);
        when(participants.findBySessionIdOrderByOrderIndexAsc(sessionId))
                .thenReturn(List.of(inherited, narrowed));
        GrantPrincipalPathResolver paths = mock(GrantPrincipalPathResolver.class);
        when(paths.resolveAgent(userId, workspaceId, sessionId.toString())).thenReturn(
                new GrantPrincipalPathResolver.AgentPath(narrowed.getPrincipalId(), List.of()));

        com.cc01cc.p.xihe.cp.service.WorkspacePermissionRootsService roots =
                mock(com.cc01cc.p.xihe.cp.service.WorkspacePermissionRootsService.class);
        when(roots.freeze(workspaceId, session.getIsolationMode(),
                new com.cc01cc.p.xihe.cp.service.WorkspacePermissionRootsService.Subject(
                        userId, sessionId.toString(), "AGENT", narrowed.getPrincipalId())))
                .thenReturn(
                new com.cc01cc.p.xihe.cp.service.WorkspacePermissionRootsService.FrozenRoots(
                        "workspace", java.util.List.of(), false, null));
        when(roots.snapshot(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new ObjectMapper().createObjectNode()
                        .put("isolation", "workspace")
                        .put("rootsStatus", "frozen"));
        RunConfigFreeze freeze = new RunConfigFreeze(mock(WorkspaceAgentRepository.class),
                participants, paths,
                roots,
                new ObjectMapper());
        ChatRun run = new ChatRun(UUID.randomUUID().toString(), sessionId.toString(), userId,
                workspaceId, "idem", "hash", "provider", "model", "none", "accepted");

        freeze.freeze(run, session, "provider", "model", null, null, true);

        var members = run.getPermissionSnapshot().path("members");
        assertEquals(2, members.size());
        assertTrue(members.get(0).path("sessionPermission").isNull());
        assertEquals("base", members.get(0).path("permissionSource").asText());
        assertEquals("action:read",
                members.get(1).path("sessionPermission").get(0).path("actionClass").asText());
        assertEquals("session", members.get(1).path("permissionSource").asText());
    }
}
