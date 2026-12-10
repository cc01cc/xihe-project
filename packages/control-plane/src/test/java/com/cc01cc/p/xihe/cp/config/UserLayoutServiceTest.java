package com.cc01cc.p.xihe.cp.config;

import com.cc01cc.p.xihe.cp.auth.entity.UserLayoutPreference;
import com.cc01cc.p.xihe.cp.auth.repository.UserLayoutPreferenceRepository;
import com.cc01cc.p.xihe.cp.workspace.service.WorkspaceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** task-1867: default read, partial patch, revision CAS, and workspace membership. */
class UserLayoutServiceTest {

    private UserLayoutPreferenceRepository repository;
    private WorkspaceService workspaces;
    private UserLayoutService service;
    private UUID userId;
    private UUID workspaceId;

    @BeforeEach
    void setUp() {
        repository = mock(UserLayoutPreferenceRepository.class);
        workspaces = mock(WorkspaceService.class);
        service = new UserLayoutService(repository, workspaces);
        userId = UUID.randomUUID();
        workspaceId = UUID.randomUUID();
    }

    @Test
    void missingGlobalRowReadsDefaultsAtRevisionZero() {
        when(repository.findGlobal(userId)).thenReturn(Optional.empty());

        UserLayoutService.LayoutView view = service.getGlobal(userId);

        assertEquals("global", view.scope());
        assertEquals(0L, view.revision());
        assertEquals(List.of(), view.sessionOrder());
        assertEquals(List.of(), view.pinnedPanelViews());
    }

    @Test
    void patchCreatesRowAtRevisionZeroAndReturnsRevisionOne() {
        when(repository.findGlobal(userId)).thenReturn(Optional.empty());
        when(repository.saveAndFlush(any(UserLayoutPreference.class))).thenAnswer(invocation -> {
            UserLayoutPreference row = invocation.getArgument(0);
            row.setRevision(1L);
            return row;
        });

        UserLayoutService.LayoutView view = service.patchGlobal(userId,
                new UserLayoutService.LayoutPatch(0L, 300, null, null, null,
                        List.of("draft", "review"), null, null));

        assertEquals(1L, view.revision());
        assertEquals(300, view.navWidth());
        assertEquals(List.of("draft", "review"), view.sessionOrder());
        assertEquals(null, view.treeWidth());
    }

    @Test
    void staleGlobalRevisionIsAConflictAndChangesNothing() {
        UserLayoutPreference row = UserLayoutPreference.create(userId, "global", null);
        row.setRevision(3L);
        when(repository.findGlobal(userId)).thenReturn(Optional.of(row));

        CpApiException error = assertThrows(CpApiException.class, () ->
                service.patchGlobal(userId,
                        new UserLayoutService.LayoutPatch(2L, 300, null, null, null,
                                null, null, null)));

        assertEquals("LAYOUT_REVISION_CONFLICT", error.getCode());
        assertEquals(3L, error.getExtra().get("currentRevision"));
        verify(repository, never()).casUpdate(any(), anyLong(), any(), any(), any(), any(),
                any(), any(), anyBoolean(), anyInt(), any());
    }

    @Test
    void patchOnlyChangesSubmittedFieldsAndUsesCas() {
        UserLayoutPreference row = UserLayoutPreference.create(userId, "global", null);
        row.setRevision(4L);
        row.setNavWidth(280);
        row.setTreeWidth(240);
        row.setSessionOrder(JsonNodeFactory.instance.arrayNode().add("a"));
        when(repository.findGlobal(userId)).thenReturn(Optional.of(row));
        when(repository.casUpdate(any(), eq(4L), eq(300), eq(240), any(), any(),
                any(), any(), anyBoolean(), eq(1), any())).thenReturn(1);
        when(repository.findById(row.getId())).thenReturn(Optional.of(row));

        UserLayoutService.LayoutView view = service.patchGlobal(userId,
                new UserLayoutService.LayoutPatch(4L, 300, null, null, null,
                        null, null, null));

        assertEquals(4L, view.revision());
        verify(repository).casUpdate(eq(row.getId()), eq(4L), eq(300), eq(240),
                eq(null), eq(null), eq(row.getSessionOrder()), eq(row.getPinnedPanelViews()),
                eq(false), eq(1), any());
    }

    @Test
    void negativeWidthIsRejectedBeforeAnyWrite() {
        UserLayoutPreference row = UserLayoutPreference.create(userId, "global", null);
        row.setRevision(1L);
        when(repository.findGlobal(userId)).thenReturn(Optional.of(row));

        CpApiException error = assertThrows(CpApiException.class, () ->
                service.patchGlobal(userId,
                        new UserLayoutService.LayoutPatch(1L, -1, null, null, null,
                                null, null, null)));

        assertEquals("INVALID_REQUEST", error.getCode());
        verify(repository, never()).casUpdate(any(), anyLong(), any(), any(), any(), any(),
                any(), any(), anyBoolean(), anyInt(), any());
    }

    @Test
    void workspaceReadRequiresMembershipAndMissingRowIsDefault() {
        when(repository.findWorkspace(userId, workspaceId)).thenReturn(Optional.empty());

        UserLayoutService.LayoutView view = service.getWorkspace(userId, workspaceId);

        assertEquals("workspace", view.scope());
        assertEquals(workspaceId.toString(), view.workspaceId());
        assertEquals(0L, view.revision());
        verify(workspaces).requireAccessibleWorkspace(workspaceId.toString(), userId.toString());
    }

    @Test
    void workspacePatchRejectsNonMemberBeforeInsert() {
        when(workspaces.requireAccessibleWorkspace(anyString(), anyString()))
                .thenThrow(new CpApiException(org.springframework.http.HttpStatus.NOT_FOUND,
                        "WORKSPACE_NOT_FOUND", "Workspace not found"));

        CpApiException error = assertThrows(CpApiException.class, () ->
                service.patchWorkspace(userId, workspaceId,
                        new UserLayoutService.LayoutPatch(0L, 300, null, null, null,
                                null, null, null)));

        assertEquals("WORKSPACE_NOT_FOUND", error.getCode());
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    void duplicateOrderEntriesAreSanitized() {
        when(repository.findGlobal(userId)).thenReturn(Optional.empty());
        when(repository.saveAndFlush(any(UserLayoutPreference.class))).thenAnswer(invocation -> {
            UserLayoutPreference row = invocation.getArgument(0);
            row.setRevision(1L);
            return row;
        });

        UserLayoutService.LayoutView view = service.patchGlobal(userId,
                new UserLayoutService.LayoutPatch(0L, null, null, null, null,
                        List.of("b", "a", "b"), List.of("code", "code"), null));

        assertEquals(List.of("b", "a"), view.sessionOrder());
        assertEquals(List.of("code"), view.pinnedPanelViews());
    }
}
