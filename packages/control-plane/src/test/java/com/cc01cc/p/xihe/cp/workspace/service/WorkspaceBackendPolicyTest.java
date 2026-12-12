package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceBackendPolicyTest {
    private static WorkspaceBackendPolicy policy(String raw) {
        WorkspaceBackendPolicy policy = new WorkspaceBackendPolicy(raw);
        policy.validate();
        return policy;
    }
    private static Workspace workspace(String executionMode) {
        Workspace workspace = new Workspace("ws");
        workspace.setExecutionMode(executionMode);
        return workspace;
    }
    @Test
    void absentValueIsDisabledAndStillStartsWithAnInformativeLog() {
        WorkspaceBackendPolicy disabled = policy(null);
        assertFalse(disabled.dockerEnabled());
        assertFalse(policy("").dockerEnabled());
        assertFalse(policy("disabled").dockerEnabled());
        assertFalse(policy("DISABLED ").dockerEnabled());
    }
    @Test
    void enabledIsTheOnlyValueThatOpensTheBackend() {
        assertTrue(policy("enabled").dockerEnabled());
        assertTrue(policy("ENABLED").dockerEnabled());
    }
    @Test
    void invalidValueFailsFastAtStartup() {
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> policy("frozen"));
        assertTrue(error.getMessage().contains(WorkspaceBackendPolicy.KEY));
    }
    @Test
    void creationIs409WhileDisabled() {
        CpApiException error = assertThrows(CpApiException.class, () -> policy(null).requireCreationAllowed());
        assertEquals(HttpStatus.CONFLICT, error.getStatus());
        assertEquals("BACKEND_DISABLED", error.getCode());
        assertTrue(error.getMessage().contains("direct_attach"));
    }
    @Test
    void creationPassesWhenEnabled() {
        policy("enabled").requireCreationAllowed();
    }
    @Test
    void operationsOnDockerWorkspacesAre503WhileDisabled() {
        CpApiException error = assertThrows(CpApiException.class,
                () -> policy(null).requireOperationAllowed(workspace("docker")));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
        assertEquals("BACKEND_DISABLED", error.getCode());
    }
    @Test
    void aNullExecutionModeKeepsTheHistoricalDockerDefault() {
        CpApiException error = assertThrows(CpApiException.class,
                () -> policy(null).requireOperationAllowed(workspace(null)));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
    }
    @Test
    void directAttachWorkspacesAreNeverGated() {
        policy(null).requireOperationAllowed(workspace("windows-host"));
        policy(null).requireOperationAllowed(workspace("windows-mxc"));
    }
    @Test
    void enabledAllowsDockerOperations() {
        policy("enabled").requireOperationAllowed(workspace("docker"));
    }
    @Test
    void nullWorkspaceIsIgnored() {
        policy(null).requireOperationAllowed(null);
    }
    @Test
    void windowsMxcAllowsASecondRoot() {
        WorkspaceBackendPolicy.requireRootCountSupported("windows-mxc", 2);
        assertTrue(WorkspaceBackendPolicy.supportsMultipleRoots("windows-mxc"));
        assertTrue(WorkspaceBackendPolicy.supportsMultipleRoots("WINDOWS-MXC"));
    }
    @Test
    void windowsHostAndMxcAreTheOnlyMultiRootModes() {
        assertTrue(WorkspaceBackendPolicy.supportsMultipleRoots("windows-host"));
        assertTrue(WorkspaceBackendPolicy.supportsMultipleRoots("WINDOWS-MXC"));
        assertFalse(WorkspaceBackendPolicy.supportsMultipleRoots("docker"));
        assertFalse(WorkspaceBackendPolicy.supportsMultipleRoots(null));
        CpApiException error = assertThrows(CpApiException.class,
                () -> WorkspaceBackendPolicy.requireRootCountSupported("docker", 2));
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatus());
        assertTrue(error.getMessage().contains("windows-mxc"));
        WorkspaceBackendPolicy.requireRootCountSupported("docker", 1);
    }
}
