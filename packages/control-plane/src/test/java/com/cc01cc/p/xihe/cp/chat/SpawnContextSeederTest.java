package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.collab.RefResolver;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.context.service.EventStoreService;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.entity.Session;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SpawnContextSeederTest {

    @Test
    void refsSeedOnlyTheVisibleResolvedReferences() {
        SessionForkService forkService = mock(SessionForkService.class);
        RefResolver refResolver = mock(RefResolver.class);
        EventStoreService eventStore = mock(EventStoreService.class);
        ObjectMapper mapper = new ObjectMapper();
        SpawnContextSeeder seeder = new SpawnContextSeeder(forkService, refResolver, eventStore, mapper);

        UUID user = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        UUID principal = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        Session child = new Session(workspace.toString(), user.toString(), "child");
        child.setId(UUID.randomUUID());
        ChatRun parent = new ChatRun(UUID.randomUUID().toString(), session.toString(),
                user.toString(), workspace.toString(), "seed-refs", "a".repeat(64),
                "provider", "model", "workspace", "running");
        parent.setAgentPrincipalId(principal);
        parent.setUserMessageId(UUID.randomUUID().toString());

        RefResolver.ResolvedRef resolved = new RefResolver.ResolvedRef(
                "task", task.toString(), workspace, "TASK-1", "owner", "open",
                "workspace", false, List.of());
        when(refResolver.resolveForAgent(eq(principal), eq(workspace), anyList(), eq(false)))
                .thenReturn(List.of(resolved));

        SpawnAgents.SpawnArguments arguments = new SpawnAgents.SpawnArguments(
                "child task", null, null, SpawnAgents.CONTEXT_MODE_REFS,
                List.of("task:" + task), null);
        int injected = seeder.seedRefs(child, parent, arguments);

        assertEquals(1, injected);
        var payload = org.mockito.ArgumentCaptor.forClass(Object.class);
        verify(eventStore).append(eq(child.getId().toString()), eq(workspace.toString()),
                eq(user.toString()), eq("session.forked"), payload.capture(), isNull(), isNull());
        ObjectNode body = mapper.valueToTree(payload.getValue());
        assertTrue(body.path("summary_seed").path("messages").isArray());
        assertTrue(body.path("summary_seed").path("messages").get(0).path("content").asText()
                .contains("TASK-1"));
    }

    @Test
    void refsThatResolveToNothingFailClosedBeforeAnySeedIsWritten() {
        SessionForkService forkService = mock(SessionForkService.class);
        RefResolver refResolver = mock(RefResolver.class);
        EventStoreService eventStore = mock(EventStoreService.class);
        SpawnContextSeeder seeder = new SpawnContextSeeder(forkService, refResolver, eventStore,
                new ObjectMapper());

        UUID user = UUID.randomUUID();
        UUID workspace = UUID.randomUUID();
        UUID principal = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        Session child = new Session(workspace.toString(), user.toString(), "child");
        child.setId(UUID.randomUUID());
        ChatRun parent = new ChatRun(UUID.randomUUID().toString(), session.toString(),
                user.toString(), workspace.toString(), "seed-refs-empty", "a".repeat(64),
                "provider", "model", "workspace", "running");
        parent.setAgentPrincipalId(principal);
        SpawnAgents.SpawnArguments arguments = new SpawnAgents.SpawnArguments(
                "child task", null, null, SpawnAgents.CONTEXT_MODE_REFS,
                List.of("task:" + UUID.randomUUID()), null);
        when(refResolver.resolveForAgent(eq(principal), eq(workspace), anyList(), eq(false)))
                .thenReturn(List.of());

        CpApiException refused = assertThrows(CpApiException.class,
                () -> seeder.seedRefs(child, parent, arguments));

        assertEquals("SPAWN_CONTEXT_REFS_UNRESOLVED", refused.getCode());
        verifyNoInteractions(eventStore);
    }

    @Test
    void forkDelegatesToTheSessionForkCopyPath() {
        SessionForkService forkService = mock(SessionForkService.class);
        SpawnContextSeeder seeder = new SpawnContextSeeder(forkService, mock(RefResolver.class),
                mock(EventStoreService.class), new ObjectMapper());
        Session source = new Session(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                "source");
        source.setId(UUID.randomUUID());
        Session child = new Session(source.getWorkspaceId(), source.getUserId(), "child");
        child.setId(UUID.randomUUID());
        when(forkService.seedSpawnFork(source, child, "anchor", source.getUserId(),
                source.getWorkspaceId())).thenReturn(3);

        assertEquals(3, seeder.seedFork(source, child, "anchor", source.getUserId(),
                source.getWorkspaceId()));

        verify(forkService).seedSpawnFork(source, child, "anchor", source.getUserId(),
                source.getWorkspaceId());
    }
}
