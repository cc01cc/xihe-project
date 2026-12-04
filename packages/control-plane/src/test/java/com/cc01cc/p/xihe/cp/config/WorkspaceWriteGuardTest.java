package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceWriteGuardTest {

    @Test
    void readMethodsAreAllowedForAnyMemberRole() {
        assertEquals(WorkspaceWriteGuard.Requirement.READ,
                WorkspaceWriteGuard.requirement("GET", "/api/v1/chat/approvals"));
        assertTrue(WorkspaceWriteGuard.allows("VIEWER", WorkspaceWriteGuard.Requirement.READ));
        assertTrue(WorkspaceWriteGuard.allows("EDITOR", WorkspaceWriteGuard.Requirement.READ));
        assertTrue(WorkspaceWriteGuard.allows("OWNER", WorkspaceWriteGuard.Requirement.READ));
    }

    @Test
    void workspaceWritesRequireEditorOrOwner() {
        assertEquals(WorkspaceWriteGuard.Requirement.WRITE,
                WorkspaceWriteGuard.requirement("POST", "/api/v1/chat"));
        assertEquals(WorkspaceWriteGuard.Requirement.WRITE,
                WorkspaceWriteGuard.requirement("POST", "/api/v1/workspaces/abc/checkpoints/revert"));
        assertEquals(WorkspaceWriteGuard.Requirement.WRITE,
                WorkspaceWriteGuard.requirement("POST", "/api/v1/rag/ingest"));
        assertEquals(WorkspaceWriteGuard.Requirement.WRITE,
                WorkspaceWriteGuard.requirement("DELETE", "/api/v1/rag/documents/doc-1"));
        assertEquals(WorkspaceWriteGuard.Requirement.READ,
                WorkspaceWriteGuard.requirement("POST", "/api/v1/rag/search"));
        assertEquals(WorkspaceWriteGuard.Requirement.READ,
                WorkspaceWriteGuard.requirement("GET", "/api/v1/rag/stats"));

        assertFalse(WorkspaceWriteGuard.allows("VIEWER", WorkspaceWriteGuard.Requirement.WRITE));
        assertTrue(WorkspaceWriteGuard.allows("EDITOR", WorkspaceWriteGuard.Requirement.WRITE));
        assertTrue(WorkspaceWriteGuard.allows("OWNER", WorkspaceWriteGuard.Requirement.WRITE));
    }

    @Test
    void workspaceLifecycleRequiresOwner() {
        assertEquals(WorkspaceWriteGuard.Requirement.MANAGE,
                WorkspaceWriteGuard.requirement("PATCH", "/api/v1/workspaces/abc"));
        // BL-174: workspace delete is capability-based, so the service authorizes it and the coarse
        // role gate must not veto an instance admin / workspace-scoped delete atom holder.
        assertEquals(WorkspaceWriteGuard.Requirement.SERVICE_CHECKED,
                WorkspaceWriteGuard.requirement("DELETE", "/api/v1/workspaces/abc"));
        assertTrue(WorkspaceWriteGuard.allows(null, WorkspaceWriteGuard.Requirement.SERVICE_CHECKED));
        assertEquals(WorkspaceWriteGuard.Requirement.MANAGE,
                WorkspaceWriteGuard.requirement("PATCH", "/api/v1/workspaces/abc/execution-mode"));
        assertEquals(WorkspaceWriteGuard.Requirement.MANAGE,
                WorkspaceWriteGuard.requirement("POST", "/api/v1/workspaces/abc/runtime/release"));

        assertFalse(WorkspaceWriteGuard.allows("VIEWER", WorkspaceWriteGuard.Requirement.MANAGE));
        assertFalse(WorkspaceWriteGuard.allows("EDITOR", WorkspaceWriteGuard.Requirement.MANAGE));
        assertTrue(WorkspaceWriteGuard.allows("OWNER", WorkspaceWriteGuard.Requirement.MANAGE));
    }

    @Test
    void userScopedWritesAreNotWorkspaceGuarded() {
        assertEquals(WorkspaceWriteGuard.Requirement.READ,
                WorkspaceWriteGuard.requirement("POST", "/api/v1/config/user/model-config"));
        assertEquals(WorkspaceWriteGuard.Requirement.READ,
                WorkspaceWriteGuard.requirement("POST", "/api/v1/credentials"));
        assertEquals(WorkspaceWriteGuard.Requirement.READ,
                WorkspaceWriteGuard.requirement("POST", "/api/v1/workspaces"));
        // MCP is classified in the controller by JSON-RPC method, not here.
        assertEquals(WorkspaceWriteGuard.Requirement.READ,
                WorkspaceWriteGuard.requirement("POST", "/api/v1/mcp"));
    }

    @Test
    void pathAddressedWorkspaceConfigIsGradedByItsController() {
        // The path workspace is the tenant context for this face (task-1863), so the guard
        // grades it as a WRITE against that workspace's role; the controller keeps the atom gate.
        assertEquals(WorkspaceWriteGuard.Requirement.WRITE,
                WorkspaceWriteGuard.requirement("PUT", "/api/v1/workspaces/abc/config/job-policy"));
        assertEquals(WorkspaceWriteGuard.Requirement.WRITE,
                WorkspaceWriteGuard.requirement(
                        "DELETE", "/api/v1/workspaces/abc/config/job-policy/defaultTimeoutSecs"));
        // The old global route is retired; it must not stay write-classified.
        assertEquals(WorkspaceWriteGuard.Requirement.READ,
                WorkspaceWriteGuard.requirement("PUT", "/api/v1/config/workspace/job-policy"));
    }
}
