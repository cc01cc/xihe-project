package com.cc01cc.p.xihe.cp.workspace.service;


import org.junit.jupiter.api.Tag;
import com.cc01cc.p.xihe.cp.workspace.entity.Workspace;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest
@ActiveProfiles("h2")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WorkspaceServiceCustomPathTest {

    @Autowired
    private WorkspaceService workspaceService;

    @Tag("docker-frozen")
    @Test
    void createWorkspace_persistsAndIsDiscoverable() {
        String userId = UUID.randomUUID().toString();
        Workspace ws = workspaceService.createWorkspace("custom-path-test", null, userId, "coding", null, "managed_import", null, "docker", null);
        assertNotNull(ws.getId());
        assertEquals("host_directory", ws.getStorageBackend());
        // storageRef is now the workspace id; host path is the Runtime's concern.
        assertEquals(ws.getId().toString(), ws.getStorageRef());
    }
}
