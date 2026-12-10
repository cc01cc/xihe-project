package com.cc01cc.p.xihe.cp.scratchpad;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.files.ChatAttachmentService;
import com.cc01cc.p.xihe.cp.files.FileStorageService;
import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadContainer;
import com.cc01cc.p.xihe.cp.scratchpad.entity.ScratchpadNotebook;
import com.cc01cc.p.xihe.cp.scratchpad.repository.ScratchpadContainerRepository;
import com.cc01cc.p.xihe.cp.scratchpad.repository.ScratchpadNotebookRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ScratchpadWriteServiceTest {

    private static final UUID OWNER = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID CONTAINER_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID NOTEBOOK_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private ScratchpadContainerRepository containers;
    private ScratchpadNotebookRepository notebooks;
    private ScratchpadWriteService service;
    private ScratchpadNotebook stored;

    @BeforeEach
    void setUp() {
        containers = mock(ScratchpadContainerRepository.class);
        notebooks = mock(ScratchpadNotebookRepository.class);
        service = new ScratchpadWriteService(containers, notebooks,
                mock(JdbcTemplate.class), mock(AuditLogger.class),
                mock(ChatAttachmentService.class), mock(FileStorageService.class));
        ScratchpadContainer container = container();
        stored = notebook();
        when(containers.findByOwnerForUpdate(ScratchpadService.OWNER_USER, OWNER))
                .thenReturn(Optional.of(container));
        when(containers.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        when(notebooks.findByIdAndContainerId(NOTEBOOK_ID, CONTAINER_ID))
                .thenReturn(Optional.of(stored));
        when(notebooks.findByContainerIdAndLastOpKey(any(), any()))
                .thenReturn(Optional.empty());
        when(notebooks.countByContainerIdAndArchivedAtIsNull(CONTAINER_ID)).thenReturn(1L);
        when(notebooks.saveAndFlush(any())).thenAnswer(call -> {
            stored = call.getArgument(0);
            return stored;
        });
    }

    @Test
    void saveReplacesTheFullBodyAndTitleAtTheExpectedRevision() {
        Map<String, Object> result = service.save(
                ScratchpadService.OWNER_USER, OWNER, NOTEBOOK_ID, Map.of(
                        "revision", 0, "operationKey", "save-1",
                        "title", "renamed", "body", "full replacement\n", "ttlDays", 14));

        assertEquals("full replacement\n", stored.getBodyMarkdown());
        assertEquals("renamed", stored.getTitle());
        assertEquals(1L, stored.getRevision());
        assertEquals(14, ((Number) result.get("ttlDays")).intValue());
    }

    @Test
    void archiveIsSoftAndRestoreKeepsTheBody() {
        service.archive(ScratchpadService.OWNER_USER, OWNER, NOTEBOOK_ID, Map.of(
                "revision", 0, "operationKey", "archive-1"));

        assertNotNull(stored.getArchivedAt());
        assertEquals("line one\n", stored.getBodyMarkdown());
        assertFalse(stored.isReadable(Instant.now()));

        service.restore(ScratchpadService.OWNER_USER, OWNER, NOTEBOOK_ID, Map.of(
                "revision", 1, "operationKey", "restore-1", "ttlDays", 3));

        assertNull(stored.getArchivedAt());
        assertEquals("line one\n", stored.getBodyMarkdown());
        assertEquals(2L, stored.getRevision());
        assertTrue(stored.isReadable(Instant.now()));
    }

    @Test
    void archiveAndRestoreRetriesReturnTheOriginalResultAfterTheStateChanges() {
        Map<String, Object> archive = Map.of(
                "revision", 0, "operationKey", "archive-replay");
        service.archive(ScratchpadService.OWNER_USER, OWNER, NOTEBOOK_ID, archive);
        assertEquals(1L, stored.getRevision());
        assertNotNull(stored.getArchivedAt());
        when(notebooks.findByContainerIdAndLastOpKey(CONTAINER_ID, "archive-replay"))
                .thenReturn(Optional.of(stored));

        Map<String, Object> archiveReplay = service.archive(
                ScratchpadService.OWNER_USER, OWNER, NOTEBOOK_ID, archive);

        assertEquals(1L, archiveReplay.get("revision"));
        assertEquals("line one\n", stored.getBodyMarkdown());

        Map<String, Object> restore = Map.of(
                "revision", 1, "operationKey", "restore-replay", "ttlDays", 3);
        service.restore(ScratchpadService.OWNER_USER, OWNER, NOTEBOOK_ID, restore);
        assertEquals(2L, stored.getRevision());
        assertNull(stored.getArchivedAt());
        when(notebooks.findByContainerIdAndLastOpKey(CONTAINER_ID, "restore-replay"))
                .thenReturn(Optional.of(stored));

        Map<String, Object> restoreReplay = service.restore(
                ScratchpadService.OWNER_USER, OWNER, NOTEBOOK_ID, restore);

        assertEquals(2L, restoreReplay.get("revision"));
        assertEquals("line one\n", stored.getBodyMarkdown());
    }

    @Test
    void createMakesTheFirstIndependentNotebookInTheContainer() {
        stored = null;
        when(notebooks.findByContainerIdAndLastOpKey(any(), any())).thenReturn(Optional.empty());

        Map<String, Object> result = service.create(
                ScratchpadService.OWNER_USER, OWNER, Map.of(
                        "title", "new notebook", "body", "hello\n",
                        "operationKey", "create-1", "ttlDays", 7));

        assertEquals("new notebook", result.get("title"));
        assertEquals(CONTAINER_ID, result.get("containerId"));
        assertFalse(result.containsKey("bodyMarkdown"));
    }

    private static ScratchpadContainer container() {
        ScratchpadContainer container = new ScratchpadContainer();
        container.setId(CONTAINER_ID);
        container.setOwnerPrincipalType(ScratchpadService.OWNER_USER);
        container.setOwnerPrincipalId(OWNER);
        container.setHomeScope(ScratchpadService.HOME_SCOPE_INSTANCE);
        container.setCreatedAt(Instant.now());
        container.setUpdatedAt(Instant.now());
        return container;
    }

    private static ScratchpadNotebook notebook() {
        ScratchpadNotebook notebook = new ScratchpadNotebook();
        notebook.setId(NOTEBOOK_ID);
        notebook.setContainerId(CONTAINER_ID);
        notebook.setTitle("initial");
        notebook.setBodyMarkdown("line one\n");
        notebook.setRevision(0);
        notebook.setTtlDays((short) 7);
        notebook.setExpiresAt(Instant.now().plusSeconds(3600));
        return notebook;
    }
}
