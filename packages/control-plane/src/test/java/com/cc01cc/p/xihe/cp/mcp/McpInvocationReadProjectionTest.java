package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.mcp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.config.DbLockTimeout;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpAttemptRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpDispatchHistoryRepository;
import com.cc01cc.p.xihe.cp.mcp.repository.McpInvocationRepository;
import com.cc01cc.p.xihe.cp.run.RunRootGrantsService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class McpInvocationReadProjectionTest {

    @Test
    void terminalAndRootGrantsUseFrozenInvocationContext() {
        UUID invocationId = UUID.randomUUID();
        McpInvocation invocation = new McpInvocation();
        invocation.setId(invocationId);
        invocation.setRunId("run-id");
        invocation.setWorkspaceId("workspace-id");
        invocation.setUserId("user-id");
        invocation.setSessionId("session-id");
        McpInvocationRepository repository = mock(McpInvocationRepository.class);
        TerminalSandboxRegistry registry = mock(TerminalSandboxRegistry.class);
        RunRootGrantsService grants = mock(RunRootGrantsService.class);
        when(repository.findById(invocationId)).thenReturn(Optional.of(invocation));
        when(grants.headerForRun("run-id")).thenReturn(Optional.of("frozen-roots"));
        McpInvocationService service = new McpInvocationService(repository, mock(McpAttemptRepository.class),
                mock(McpDispatchHistoryRepository.class), mock(ChatRunRepository.class), mock(DbLockTimeout.class),
                null, registry, grants, mock(org.springframework.transaction.PlatformTransactionManager.class));

        service.beginTerminalSandbox(invocationId);

        verify(registry).begin(new TerminalSandboxRegistry.BeginContext(invocationId, "run-id", "workspace-id",
                "user-id", "session-id"));
        assertEquals(Optional.of("frozen-roots"), service.rootGrantsHeaderForRun("run-id"));
    }

    @Test
    void toolNamesByCallForRunReturnsFirstNameByCaseInsensitiveCallId() {
        String runId = "run-1";
        McpInvocation first = invocation("CALL-A", "shell");
        McpInvocation duplicate = invocation("call-a", "different");
        McpInvocation withoutName = invocation("call-b", null);
        McpInvocation withoutCallId = invocation(null, "ignored");
        McpInvocationRepository repository = mock(McpInvocationRepository.class);
        when(repository.findByRunIdOrderByCreatedAtAsc(runId))
                .thenReturn(List.of(first, duplicate, withoutName, withoutCallId));
        McpInvocationService service = new McpInvocationService(
                repository, mock(McpAttemptRepository.class),
                mock(McpDispatchHistoryRepository.class),
                mock(ChatRunRepository.class),
                mock(DbLockTimeout.class),
                mock(org.springframework.transaction.PlatformTransactionManager.class));

        assertEquals(Map.of("call-a", "shell"), service.toolNamesByCallForRun(runId));
    }

    @Test
    void perCallRootGrantsUseTheCallArguments() throws Exception {
        RunRootGrantsService grants = mock(RunRootGrantsService.class);
        when(grants.headerForCall(eq("run-id"), eq("write_file"), any()))
                .thenReturn(Optional.of("[\"call-roots\"]"));
        McpInvocationService service = new McpInvocationService(
                mock(McpInvocationRepository.class),
                mock(McpAttemptRepository.class),
                mock(McpDispatchHistoryRepository.class),
                mock(ChatRunRepository.class),
                mock(DbLockTimeout.class),
                null, null, grants,
                mock(org.springframework.transaction.PlatformTransactionManager.class));

        assertEquals(Optional.of("[\"call-roots\"]"), service.rootGrantsHeaderForCall(
                "run-id", "write_file",
                new tools.jackson.databind.ObjectMapper()
                        .readTree("{\"path\":\"C:/ws/a.ts\"}")));
    }

    @Test
    void workingRootHeaderUsesTheRunsFrozenSnapshot() {
        UUID runId = UUID.randomUUID();
        UUID rootId = UUID.randomUUID();
        ChatRun run = new ChatRun();
        run.setId(runId);
        run.getWorkingRoot().setRootId(rootId);
        ChatRunRepository runs = mock(ChatRunRepository.class);
        when(runs.findById(runId)).thenReturn(Optional.of(run));
        McpInvocationService service = new McpInvocationService(
                mock(McpInvocationRepository.class),
                mock(McpAttemptRepository.class),
                mock(McpDispatchHistoryRepository.class),
                runs,
                mock(DbLockTimeout.class),
                mock(org.springframework.transaction.PlatformTransactionManager.class));

        assertEquals(Optional.of(rootId.toString()),
                service.workingRootIdForRun(runId.toString()));
        assertEquals(Optional.empty(), service.workingRootIdForRun("not-a-uuid"));
    }

    private static McpInvocation invocation(String toolCallId, String toolName) {
        McpInvocation invocation = new McpInvocation();
        invocation.setToolCallId(toolCallId);
        invocation.setToolName(toolName);
        return invocation;
    }
}
