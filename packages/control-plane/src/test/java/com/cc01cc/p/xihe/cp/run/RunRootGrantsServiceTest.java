package com.cc01cc.p.xihe.cp.run;

import com.fasterxml.jackson.databind.JsonNode;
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

    private final RunPermissionSnapshotReader snapshots =
            mock(RunPermissionSnapshotReader.class);
    private final RunRootGrantsService service =
            new RunRootGrantsService(snapshots, new ObjectMapper());

    @Test
    void scopedRunExposesOnlyTheFrozenRoots() throws Exception {
        UUID runId = UUID.randomUUID();
        when(snapshots.snapshotForRun(runId.toString())).thenReturn(Optional.of(run("""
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
        when(snapshots.snapshotForRun(runId.toString())).thenReturn(Optional.of(run("""
                {"isolation":"workspace","roots":[{"rootId":"ws","access":"write"}]}
                """)));

        assertFalse(service.forRun(runId.toString()).isPresent());
        assertFalse(service.headerForRun(runId.toString()).isPresent());
    }

    @Test
    void scopedWithoutRootsIsPresentAndEmptySoRuntimeFailsClosed() throws Exception {
        UUID runId = UUID.randomUUID();
        when(snapshots.snapshotForRun(runId.toString())).thenReturn(Optional.of(run(
                "{\"isolation\":\"scoped\",\"roots\":[]}")));

        Optional<List<Map<String, String>>> grants = service.forRun(runId.toString());

        assertTrue(grants.isPresent());
        assertTrue(grants.get().isEmpty());
    }

    @Test
    void malformedRootsDegradeToAnEmptyScopedSet() throws Exception {
        UUID runId = UUID.randomUUID();
        when(snapshots.snapshotForRun(runId.toString())).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[{"rootId":"","access":"read"}]}
                """)));

        Optional<List<Map<String, String>>> grants = service.forRun(runId.toString());

        assertTrue(grants.isPresent());
        assertTrue(grants.get().isEmpty());
    }

    private static JsonNode run(String snapshot) throws Exception {
        return new ObjectMapper().readTree(snapshot);
    }
}
