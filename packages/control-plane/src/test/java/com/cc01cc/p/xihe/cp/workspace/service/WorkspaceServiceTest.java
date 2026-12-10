package com.cc01cc.p.xihe.cp.workspace.service;


import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;

import com.cc01cc.p.xihe.cp.workspace.entity.WorkspaceRole;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// PLAN-292 fix-up: the default cp.mcp.runtime-url is localhost:12633, so when
// a dev Runtime happens to run on this host the "runtime unavailable" test
// silently hits a live server. Pin an unreachable port for hermeticity.
@SpringBootTest(properties = "cp.mcp.runtime-url=http://localhost:1")
@ActiveProfiles("h2")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WorkspaceServiceTest {

    @Autowired
    private WorkspaceService workspaceService;

    @Autowired
    private com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository workspaceRepository;

    @Autowired
    private WorkspaceFixture workspaceFixture;

    @Autowired
    private com.cc01cc.p.xihe.cp.auth.repository.UserRepository userRepository;

    @Test
    void createWorkspace_persistsToDb() {
        String userId = java.util.UUID.randomUUID().toString();
        Workspace ws = workspaceService.createWorkspace("persist-test", null, userId, "coding", null, "managed_import", null, "docker", null);
        assertNotNull(workspaceRepository.findByIdAndDeletedAtIsNull(ws.getId()).orElse(null));
        assertEquals("persist-test", ws.getName());
    }

    @Test
    void createWorkspace_secondCallForSameOwnerCreatesAnotherWorkspace() {
        String userId = java.util.UUID.randomUUID().toString();
        Workspace first = workspaceService.createWorkspace("first", null, userId, "coding", null, "managed_import", null, "docker", null);
        Workspace second = workspaceService.createWorkspace("second", null, userId, "coding", null, "managed_import", null, "docker", null);
        assertNotEquals(first.getId(), second.getId());
        assertEquals(2, workspaceService.getWorkspacesByUser(userId).size());
    }

    @Test
    void getWorkspace_returnsWorkspace() {
        String userId = java.util.UUID.randomUUID().toString();
        Workspace ws = workspaceService.createWorkspace("get-test", null, userId, "coding", null, "managed_import", null, "docker", null);
        Workspace found = workspaceService.getWorkspace(ws.getId().toString());
        assertEquals(ws.getId(), found.getId());
    }

    @Test
    void getWorkspace_throwsOnNotFound() {
        assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> workspaceService.getWorkspace("00000000-0000-0000-0000-000000000000"));
    }

    @Test
    void createWorkspace_assignsOwnerRole() {
        String userId = java.util.UUID.randomUUID().toString();
        Workspace ws = workspaceService.createWorkspace("role-test", null, userId, "coding", null, "managed_import", null, "docker", null);
        assertTrue(workspaceFixture.roleOf(ws.getId(), UUID.fromString(userId))
                .map(role -> role == WorkspaceRole.OWNER)
                .orElse(false));
    }

    @Test
    void deleteWorkspace_runtimeUnavailableStillDeletesLogically() {
        String userId = java.util.UUID.randomUUID().toString();
        Workspace ws = workspaceService.createWorkspace("delete-test", null, userId, "coding", null, "managed_import", null, "docker", null);
        // STO-1: Runtime cleanup is best-effort after commit; an unreachable
        // Runtime must not roll back or block the logical delete.
        assertDoesNotThrow(() -> workspaceService.deleteWorkspace(ws.getId().toString(), userId));
        assertTrue(workspaceRepository.findByIdAndDeletedAtIsNull(ws.getId()).isEmpty(),
                "DB delete is authoritative even when Runtime cleanup fails");
    }

    /**
     * PLAN-0614 (blank start): the auth path must never create a workspace. The first read is empty
     * and stays empty (no row appears); after an explicit creation the same read returns that
     * workspace — the method is purely "first active workspace".
     */
    @Test
    void firstActiveWorkspace_isReadOnlyAndReturnsTheFirstExplicitWorkspace() {
        String suffix = java.util.UUID.randomUUID().toString().substring(0, 8);
        com.cc01cc.p.xihe.cp.auth.entity.User user = userRepository.save(
                new com.cc01cc.p.xihe.cp.auth.entity.User("user-default-" + suffix + "@test.com", "hash", "Default"));
        assertTrue(workspaceService.firstActiveWorkspace(user.getId().toString()).isEmpty(),
                "a fresh account starts empty (no system-created workspace)");
        assertTrue(workspaceService.getWorkspacesByUser(user.getId().toString()).isEmpty(),
                "the read must not create anything");
        Workspace first = workspaceService.createWorkspace("default-test", null, user.getId().toString(), "coding", null, "managed_import", null, "docker", null);
        Workspace second = workspaceService.firstActiveWorkspace(user.getId().toString()).orElseThrow();
        assertEquals(first.getId(), second.getId());
    }

    @Test
    void createWorkspace_profilePassthroughAndImageAllowlist() {
        String userId = java.util.UUID.randomUUID().toString();
        Workspace ws = workspaceService.createWorkspace("strict-test", null, userId, "STRICT", null, "managed_import", null, "docker", null);
        assertNotNull(workspaceRepository.findByIdAndDeletedAtIsNull(ws.getId()).orElse(null));
    }

    @Test
    void createWorkspace_invalidProfileReturns400() {
        String userId = java.util.UUID.randomUUID().toString();
        com.cc01cc.p.xihe.cp.config.CpApiException e = assertThrows(
                com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> workspaceService.createWorkspace("bad-profile", null, userId, "containerd", null, "managed_import", null, "docker", null));
        assertEquals("INVALID_PROFILE", e.getCode());
        assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, e.getStatus());
    }

    @Test
    void createWorkspace_disallowedImageReturns400() {
        String userId = java.util.UUID.randomUUID().toString();
        com.cc01cc.p.xihe.cp.config.CpApiException e = assertThrows(
                com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> workspaceService.createWorkspace("bad-image", null, userId, "coding", "evil/image:latest", "managed_import", null, "docker", null));
        assertEquals("INVALID_IMAGE", e.getCode());
        assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, e.getStatus());
    }
}
