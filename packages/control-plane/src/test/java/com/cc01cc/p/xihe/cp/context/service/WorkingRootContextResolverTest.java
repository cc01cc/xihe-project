package com.cc01cc.p.xihe.cp.context.service;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkingRootContextResolverTest {

    private static final String SESSION = UUID.randomUUID().toString();
    private static final String WORKSPACE = UUID.randomUUID().toString();
    private static final UUID RUN = UUID.randomUUID();
    private static final UUID WORKING = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();

    private final ChatRunRepository runs = mock(ChatRunRepository.class);
    private final WorkingRootContextResolver resolver = new WorkingRootContextResolver(runs);

    @AfterEach
    void clearMdc() {
        MDC.remove("chatRunId");
    }

    @Test
    void currentRunUsesTheFrozenRootAndAllowsOnlyPermissionRoots() {
        MDC.put("chatRunId", RUN.toString());
        when(runs.findById(RUN)).thenReturn(Optional.of(run()));

        WorkingRootContextResolver.Binding working =
                resolver.currentRun(SESSION, WORKSPACE);
        assertEquals(WORKING.toString(), working.rootId());
        assertEquals(WORKING.toString(), working.workingRootId());

        WorkingRootContextResolver.Binding crossRoot =
                resolver.requireRunRoot(RUN.toString(), SESSION, WORKSPACE, OTHER.toString());
        assertEquals(OTHER.toString(), crossRoot.rootId());
        assertEquals(WORKING.toString(), crossRoot.workingRootId());
    }

    @Test
    void missingMdcOrUnfrozenSnapshotFailsClosed() {
        CpApiException missingRun = assertThrows(CpApiException.class,
                () -> resolver.currentRun(SESSION, WORKSPACE));
        assertEquals(WorkingRootContextResolver.CODE_ROOT_ID_REQUIRED, missingRun.getCode());

        MDC.put("chatRunId", RUN.toString());
        ChatRun unfrozen = run();
        unfrozen.getWorkingRoot().setRootId(null);
        when(runs.findById(RUN)).thenReturn(Optional.of(unfrozen));
        CpApiException missingSnapshot = assertThrows(CpApiException.class,
                () -> resolver.currentRun(SESSION, WORKSPACE));
        assertEquals(WorkingRootContextResolver.CODE_WORKING_ROOT_SNAPSHOT_MISSING,
                missingSnapshot.getCode());
    }

    @Test
    void undeclaredRootIsRejectedAndCannotFallBackToTheWorkingRoot() {
        when(runs.findById(RUN)).thenReturn(Optional.of(run()));
        CpApiException error = assertThrows(CpApiException.class,
                () -> resolver.requireRunRoot(RUN.toString(), SESSION, WORKSPACE,
                        UUID.randomUUID().toString()));
        assertEquals(WorkingRootContextResolver.CODE_ROOT_NOT_DECLARED, error.getCode());
    }

    private ChatRun run() {
        ChatRun run = new ChatRun();
        run.setId(RUN);
        run.setSessionId(SESSION);
        run.setWorkspaceId(WORKSPACE);
        run.getWorkingRoot().setRootId(WORKING);
        run.getWorkingRoot().setHostPath("H:/workspace/working");
        run.getWorkingRoot().setSource("workspace_default");
        run.getWorkingRoot().setResolvedAt(Instant.parse("2026-12-08T00:00:00Z"));
        ObjectNode snapshot = new ObjectMapper().createObjectNode();
        var roots = snapshot.putArray("roots");
        roots.addObject().put("rootId", WORKING.toString()).put("access", "write");
        roots.addObject().put("rootId", OTHER.toString()).put("access", "read");
        run.setPermissionSnapshot(snapshot);
        return run;
    }
}
