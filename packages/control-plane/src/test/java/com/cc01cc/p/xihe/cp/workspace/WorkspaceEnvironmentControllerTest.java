package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.runtime.RuntimeJobClient;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceEnvironmentControllerTest {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private RuntimeJobClient.JobCapabilityResult capability(String json) {
        try {
            return new RuntimeJobClient.JobCapabilityResult(true, false, objectMapper.readTree(json), null);
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }
    @Test
    void passesThroughRuntimeCapabilityWithIsolationMarker() {
        Map<String, Object> view = WorkspaceEnvironmentController.jobCapabilityView(
                "windows-mxc",
                capability("{\"backendKind\":\"windows-mxc\",\"backendRevision\":\"builtin\","
                        + "\"maturity\":\"experimental\",\"executionMode\":\"windows-mxc\","
                        + "\"canStart\":true,\"canCancel\":true,\"canStreamOutput\":true,"
                        + "\"canIsolateFilesystem\":true,\"available\":true,"
                        + "\"unavailableReason\":null}"));
        assertEquals("windows-mxc", view.get("backendKind"));
        assertEquals("experimental", view.get("maturity"));
        assertEquals(true, view.get("canStart"));
        assertEquals(true, view.get("canIsolateFilesystem"));
        assertEquals(true, view.get("available"));
        assertNull(view.get("unavailableReason"));
        assertNotNull(view.get("checkedAt"));
        assertNotNull(view.get("fileOperations"));
        tools.jackson.databind.JsonNode fileOps = objectMapper.convertValue(
                view.get("fileOperations"), tools.jackson.databind.JsonNode.class);
        assertTrue(fileOps.isObject(), "fileOperations must be an object: " + fileOps);
        assertEquals(
                "v1",
                fileOps.path("contractVersion").asText(null),
                "contractVersion must be v1: " + fileOps);
    }
    @Test
    void fileOperationsDocumentIsLoweredToPlainJsonValues() {
        Map<String, Object> view = WorkspaceEnvironmentController.jobCapabilityView(
                "windows-host",
                capability("{\"backendKind\":\"windows-host\",\"canStart\":true,\"available\":true,"
                        + "\"fileOperations\":{\"contractVersion\":\"v1\",\"executionMode\":\"windows-host\","
                        + "\"operations\":{\"read_file\":{\"available\":true}}}}"));
        Object fileOperations = view.get("fileOperations");
        assertTrue(fileOperations instanceof Map, "fileOperations must be a plain Map: " + fileOperations);
        @SuppressWarnings("unchecked")
        Map<String, Object> document = (Map<String, Object>) fileOperations;
        assertEquals("v1", document.get("contractVersion"));
        assertNoJackson2Node(view, "$");
    }
    private static void assertNoJackson2Node(Object value, String path) {
        assertFalse(value instanceof tools.jackson.databind.JsonNode,
                "Jackson-2 node leaked into the response at " + path + ": " + value);
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, nested) -> assertNoJackson2Node(nested, path + "." + key));
        } else if (value instanceof java.util.List<?> list) {
            for (int index = 0; index < list.size(); index++) {
                assertNoJackson2Node(list.get(index), path + "[" + index + "]");
            }
        }
    }
    @Test
    void hostCapabilityCarriesTheUnrestrictedMarker() {
        Map<String, Object> view = WorkspaceEnvironmentController.jobCapabilityView(
                "windows-host",
                capability("{\"backendKind\":\"windows-host\",\"canStart\":true,"
                        + "\"canIsolateFilesystem\":false,\"available\":true}"));
        assertEquals(false, view.get("canIsolateFilesystem"));
        assertEquals(true, view.get("available"));
    }
    @Test
    void containerJobsAndUnreachableRuntimeBothStayUnavailable() {
        Map<String, Object> container = WorkspaceEnvironmentController.jobCapabilityView(
                "docker", new RuntimeJobClient.JobCapabilityResult(true, true, null, null));
        assertEquals("docker", container.get("backendKind"));
        assertEquals(false, container.get("available"));
        assertEquals("CONTAINER_JOBS_SERVED_BY_DOCKER", container.get("unavailableReason"));
        Map<String, Object> unreachable = WorkspaceEnvironmentController.jobCapabilityView(
                "windows-host", new RuntimeJobClient.JobCapabilityResult(false, false, null, null));
        assertEquals("windows-host", unreachable.get("backendKind"));
        assertEquals(false, unreachable.get("available"));
        assertEquals("RUNTIME_UNREACHABLE", unreachable.get("unavailableReason"));
    }
    @Test
    void forbiddenTransportKeysNeverReachTheResponse() {
        Map<String, Object> view = WorkspaceEnvironmentController.jobCapabilityView(
                "windows-mxc",
                capability("{\"backendKind\":\"windows-mxc\",\"canStart\":true,\"available\":true,"
                        + "\"policyPath\":\"C:/secret/policy.json\",\"pid\":42,"
                        + "\"wrapperPid\":7,\"mxcTier\":\"tier1\"}"));
        for (String forbidden : new String[]{"policyPath", "pid", "wrapperPid", "mxcTier"}) {
            assertFalse(view.containsKey(forbidden), "leaked " + forbidden + ": " + view);
        }
        assertTrue(
                java.util.Set.of(
                        "backendKind", "backendRevision", "maturity", "executionMode", "canStart",
                        "canCancel", "canStreamOutput", "canIsolateFilesystem", "available",
                        "unavailableReason", "fileOperations", "checkedAt")
                        .containsAll(view.keySet()),
                "unexpected keys: " + view.keySet());
    }
    @Test
    void runtimeProblemCodeIsSurfacedInsteadOfUnreachable() {
        Map<String, Object> view = WorkspaceEnvironmentController.jobCapabilityView(
                "windows-host",
                RuntimeJobClient.JobCapabilityResult.problemResult("DIRECTORY_NOT_FOUND"));
        assertEquals(false, view.get("available"));
        assertEquals("DIRECTORY_NOT_FOUND", view.get("unavailableReason"));
    }
    @Test
    void runtimeFailureProjectsAsBlockedAndKeepsTheWorkspaceView() {
        Map<String, Object> unavailable = WorkspaceEnvironmentController.runtimeStatusUnavailableView();
        assertEquals("blocked", unavailable.get("status"));
        assertEquals("Runtime status unavailable", unavailable.get("lastError"));
        assertEquals("blocked", WorkspaceEnvironmentController.mapRuntimeState("failed"));
        assertEquals("materializing", WorkspaceEnvironmentController.mapRuntimeState("creating"));
        assertEquals("ready", WorkspaceEnvironmentController.mapRuntimeState("ready"));
    }
    @Test
    void unboundIsTheProjectionForReleasedOrMissingRuntimeStatus() {
        assertEquals("unbound", WorkspaceEnvironmentController.mapRuntimeState("released"));
        assertEquals("unbound", WorkspaceEnvironmentController.mapRuntimeState(""));
        assertEquals("unbound", WorkspaceEnvironmentController.mapRuntimeState(null));
    }
}
