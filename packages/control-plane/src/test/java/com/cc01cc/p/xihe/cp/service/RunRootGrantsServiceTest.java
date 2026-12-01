package com.cc01cc.p.xihe.cp.service;

import com.cc01cc.p.xihe.cp.entity.ChatRun;
import com.cc01cc.p.xihe.cp.repository.ChatRunRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RunRootGrantsServiceTest {

    private final ChatRunRepository runs = mock(ChatRunRepository.class);
    private final RunRootGrantsService service = new RunRootGrantsService(runs, new ObjectMapper());

    @Test
    void scopedRunExposesOnlyTheFrozenRoots() throws Exception {
        UUID runId = UUID.randomUUID();
        when(runs.findById(runId)).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[
                  {"rootId":"ws","access":"read"},
                  {"rootId":"ws:git","access":"write"}
                ]}
                """)));

        Optional<List<Map<String, String>>> grants = service.forRun(runId.toString());

        assertTrue(grants.isPresent());
        assertEquals(List.of(
                Map.of("rootId", "ws", "access", "read"),
                Map.of("rootId", "ws:git", "access", "write")), grants.get());
        assertTrue(service.headerForRun(runId.toString()).orElseThrow().contains("\"rootId\":\"ws\""));
    }

    @Test
    void workspaceModeHasNoHeader() throws Exception {
        UUID runId = UUID.randomUUID();
        when(runs.findById(runId)).thenReturn(Optional.of(run("""
                {"isolation":"workspace","roots":[{"rootId":"ws","access":"write"}]}
                """)));

        assertFalse(service.forRun(runId.toString()).isPresent());
        assertFalse(service.headerForRun(runId.toString()).isPresent());
    }

    @Test
    void scopedWithoutRootsIsPresentAndEmptySoRuntimeFailsClosed() throws Exception {
        UUID runId = UUID.randomUUID();
        when(runs.findById(runId)).thenReturn(Optional.of(run(
                "{\"isolation\":\"scoped\",\"roots\":[]}")));

        Optional<List<Map<String, String>>> grants = service.forRun(runId.toString());

        assertTrue(grants.isPresent());
        assertTrue(grants.get().isEmpty());
    }

    @Test
    void malformedRootsDegradeToAnEmptyScopedSet() throws Exception {
        UUID runId = UUID.randomUUID();
        when(runs.findById(runId)).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[{"rootId":"","access":"read"}]}
                """)));

        Optional<List<Map<String, String>>> grants = service.forRun(runId.toString());

        assertTrue(grants.isPresent());
        assertTrue(grants.get().isEmpty());
    }

    private static ChatRun run(String snapshot) throws Exception {
        ChatRun run = new ChatRun();
        run.setPermissionSnapshot(new ObjectMapper().readTree(snapshot));
        return run;
    }
}
