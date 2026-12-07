package com.cc01cc.p.xihe.cp.run;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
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
    void callScopeUsesWorkspaceRootContractWithoutWideningFrozenAccess() throws Exception {
        String runId = UUID.randomUUID().toString();
        RunWorkspaceRootsReader roots = mock(RunWorkspaceRootsReader.class);
        RunRootGrants contract = new RunRootGrantsService(snapshots, roots, new ObjectMapper());
        when(snapshots.workspaceIdForRun(runId)).thenReturn("workspace");
        when(snapshots.snapshotForRun(runId)).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[{"rootId":"ws","access":"read"}]}
                """)));
        when(roots.declaredRootsForRun("workspace")).thenReturn(List.of(
                Map.of("rootId", "ws", "hostPath", "C:/ws", "access", "write")));

        assertEquals(List.of(Map.of("rootId", "ws", "access", "read")),
                contract.forCall(runId, "read_file", run("{\"path\":\"C:/ws/a.txt\"}")).orElseThrow());
        assertTrue(contract.forCall(runId, "write_file", run("{\"path\":\"C:/ws/a.txt\"}"))
                .orElseThrow().isEmpty());
    }

    @Test
    void aStaleSnapshotCannotWidenACurrentlyDeclaredReadRoot() throws Exception {
        String runId = UUID.randomUUID().toString();
        RunWorkspaceRootsReader roots = mock(RunWorkspaceRootsReader.class);
        RunRootGrants contract = new RunRootGrantsService(snapshots, roots, new ObjectMapper());
        when(snapshots.workspaceIdForRun(runId)).thenReturn("workspace");
        when(snapshots.snapshotForRun(runId)).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[{"rootId":"ws","access":"write"}]}
                """)));
        when(roots.declaredRootsForRun("workspace")).thenReturn(List.of(
                Map.of("rootId", "ws", "hostPath", "C:/ws", "access", "read")));

        assertEquals(List.of(Map.of("rootId", "ws", "access", "read")),
                contract.forCall(runId, "read_file", run("{\"path\":\"C:/ws/a.txt\"}")).orElseThrow(),
                "the declaration is a ceiling even when the old snapshot says write");
        assertTrue(contract.forCall(runId, "write_file", run("{\"path\":\"C:/ws/a.txt\"}"))
                .orElseThrow().isEmpty());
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
    void frozenWorkingRootIsReadFromTheRunSnapshotReader() {
        String runId = UUID.randomUUID().toString();
        when(snapshots.workingRootIdForRun(runId)).thenReturn(Optional.of("root-frozen"));

        assertEquals(Optional.of("root-frozen"), service.workingRootIdForRun(runId));
        assertEquals(Optional.empty(), service.workingRootIdForRun(" "));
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

    @Test
    void perCallNarrowsToTheTargetRootAndKeepsOnlyItsAccess() throws Exception {
        UUID runId = UUID.randomUUID();
        when(snapshots.snapshotForRun(runId.toString())).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[
                  {"rootId":"ws","access":"write"},
                  {"rootId":"other","access":"read"}
                ]}
                """)));
        List<Map<String, String>> declared = List.of(
                Map.of("rootId", "ws", "hostPath", "C:/ws", "access", "write"),
                Map.of("rootId", "other", "hostPath", "C:/other", "access", "read"));

        var scope = service.forCall(runId.toString(), "write_file",
                run("{\"path\":\"C:\\\\ws\\\\src\\\\a.ts\"}"), declared).orElseThrow();

        assertEquals(List.of(Map.of("rootId", "ws", "access", "write")), scope);
    }

    @Test
    void siblingAndParentTraversalTargetsFailClosed() throws Exception {
        UUID runId = UUID.randomUUID();
        when(snapshots.snapshotForRun(runId.toString())).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[
                  {"rootId":"ws","access":"write"},
                  {"rootId":"other","access":"write"}
                ]}
                """)));
        List<Map<String, String>> declared = List.of(
                Map.of("rootId", "ws", "hostPath", "C:/ws", "access", "write"),
                Map.of("rootId", "other", "hostPath", "C:/other", "access", "write"));

        assertTrue(service.forCall(runId.toString(), "write_file",
                run("{\"path\":\"C:\\\\other2\\\\a.ts\"}"), declared).orElseThrow().isEmpty());
        assertTrue(service.forCall(runId.toString(), "write_file",
                run("{\"path\":\"C:\\\\ws\\\\..\\\\other\\\\a.ts\"}"), declared)
                .orElseThrow().isEmpty());
    }

    @Test
    void readOnlyTargetRootRejectsWriteButAcceptsRead() throws Exception {
        UUID runId = UUID.randomUUID();
        when(snapshots.snapshotForRun(runId.toString())).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[{"rootId":"ws","access":"read"}]}
                """)));
        List<Map<String, String>> declared = List.of(
                Map.of("rootId", "ws", "hostPath", "C:/ws", "access", "read"));

        assertTrue(service.forCall(runId.toString(), "write_file",
                run("{\"path\":\"C:\\\\ws\\\\a.ts\"}"), declared).orElseThrow().isEmpty());
        assertEquals(List.of(Map.of("rootId", "ws", "access", "read")),
                service.forCall(runId.toString(), "read_file",
                        run("{\"path\":\"C:\\\\ws\\\\a.ts\"}"), declared).orElseThrow());
    }

    @Test
    void gitCommitNeedsTheIndependentGitRoot() throws Exception {
        UUID runId = UUID.randomUUID();
        when(snapshots.snapshotForRun(runId.toString())).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[{"rootId":"ws","access":"write"}]}
                """)));
        List<Map<String, String>> declared = List.of(
                Map.of("rootId", "ws", "hostPath", "C:/ws", "access", "write"));

        assertTrue(service.forCall(runId.toString(), "execute_command",
                run("{\"cwd\":\"C:/ws\",\"command\":\"git\",\"args\":[\"commit\",\"-m\",\"x\"]}"),
                declared).orElseThrow().isEmpty());
    }

    @Test
    void gitCommitPassesWhenWorkTreeAndGitRootsAreBothGranted() throws Exception {
        UUID runId = UUID.randomUUID();
        when(snapshots.snapshotForRun(runId.toString())).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[
                  {"rootId":"ws","access":"write"},
                  {"rootId":"ws:git","access":"write"}
                ]}
                """)));
        List<Map<String, String>> declared = List.of(
                Map.of("rootId", "ws", "hostPath", "C:/ws", "access", "write"),
                Map.of("rootId", "ws:git", "hostPath", "C:/ws/.git", "access", "write"));

        var scope = service.forCall(runId.toString(), "execute_command",
                run("{\"cwd\":\"C:/ws\",\"command\":\"git\",\"args\":[\"commit\",\"-m\",\"x\"]}"),
                declared).orElseThrow();

        assertEquals(List.of(
                Map.of("rootId", "ws", "access", "write"),
                Map.of("rootId", "ws:git", "access", "write")), scope);
    }

    @Test
    void missingTargetFailsClosedForAFileTool() throws Exception {
        UUID runId = UUID.randomUUID();
        when(snapshots.snapshotForRun(runId.toString())).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[{"rootId":"ws","access":"write"}]}
                """)));
        List<Map<String, String>> declared = List.of(
                Map.of("rootId", "ws", "hostPath", "C:/ws", "access", "write"));

        assertTrue(service.forCall(runId.toString(), "write_file", run("{}"), declared)
                .orElseThrow().isEmpty());
    }

    @Test
    void execWithoutCwdUsesTheRunDefaultSet() throws Exception {
        UUID runId = UUID.randomUUID();
        when(snapshots.snapshotForRun(runId.toString())).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[{"rootId":"ws","access":"write"}]}
                """)));
        List<Map<String, String>> declared = List.of(
                Map.of("rootId", "ws", "hostPath", "C:/ws", "access", "write"));

        assertEquals(List.of(Map.of("rootId", "ws", "access", "write")),
                service.forCall(runId.toString(), "execute_command",
                        run("{\"command\":\"curl\"}"), declared).orElseThrow());
    }

    @Test
    void relativeTargetResolvesAgainstThePrimaryRootOnly() throws Exception {
        UUID runId = UUID.randomUUID();
        when(snapshots.snapshotForRun(runId.toString())).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[{"rootId":"ws","access":"write"}]}
                """)));
        List<Map<String, String>> declared = List.of(
                Map.of("rootId", "ws", "hostPath", "C:/ws", "access", "write"));

        assertEquals(List.of(Map.of("rootId", "ws", "access", "write")),
                service.forCall(runId.toString(), "write_file",
                        run("{\"path\":\"src/a.ts\"}"), declared).orElseThrow());
    }

    @Test
    void unresolvedDeclarationFailsTheTargetCallClosed() throws Exception {
        UUID runId = UUID.randomUUID();
        when(snapshots.snapshotForRun(runId.toString())).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[{"rootId":"ws","access":"write"}]}
                """)));

        assertTrue(service.forCall(runId.toString(), "write_file",
                run("{\"path\":\"C:/ws/a.ts\"}")).orElseThrow().isEmpty());
        assertEquals(List.of(Map.of("rootId", "ws", "access", "write")),
                service.forCall(runId.toString(), "execute_command",
                        run("{\"command\":\"echo\"}")).orElseThrow());
    }

    @Test
    void missingDeclarationKeepsRunDefaultOnlyForNoTargetCalls() throws Exception {
        UUID runId = UUID.randomUUID();
        when(snapshots.snapshotForRun(runId.toString())).thenReturn(Optional.of(run("""
                {"isolation":"scoped","roots":[{"rootId":"ws","access":"write"}]}
                """)));

        assertEquals(List.of(Map.of("rootId", "ws", "access", "write")),
                service.forCall(runId.toString(), "execute_command",
                        run("{\"command\":\"curl\"}")).orElseThrow());
        assertTrue(service.forCall(runId.toString(), "execute_command",
                        run("{\"cwd\":\"C:/ws\",\"command\":\"curl\"}")).orElseThrow().isEmpty());
    }
}
