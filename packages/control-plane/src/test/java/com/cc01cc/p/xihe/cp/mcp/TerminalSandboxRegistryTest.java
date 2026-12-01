package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.entity.TerminalSandbox;
import com.cc01cc.p.xihe.cp.repository.TerminalSandboxRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TerminalSandboxRegistryTest {

    private final TerminalSandboxRepository repository = mock(TerminalSandboxRepository.class);
    private final TerminalSandboxRegistry registry =
            new TerminalSandboxRegistry(repository, new ObjectMapper());

    @Test
    void beginPersistsPendingWithInvocationAndRunBeforeRuntime() {
        when(repository.findByInvocationId(any())).thenReturn(Optional.empty());
        when(repository.findByRunId(any())).thenReturn(Optional.empty());
        when(repository.saveAndFlush(any(TerminalSandbox.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        TerminalSandboxRegistry.Registration registration = registry.begin(invocation());

        ArgumentCaptor<TerminalSandbox> saved = ArgumentCaptor.forClass(TerminalSandbox.class);
        verify(repository).saveAndFlush(saved.capture());
        TerminalSandbox row = saved.getValue();
        assertEquals(TerminalSandbox.STATUS_PENDING, row.getStatus());
        assertEquals(invocationId(), row.getInvocationId());
        assertEquals(runId(), row.getRunId());
        assertNotNull(row.getStartedAt());
        assertEquals(invocationId(), registration.invocationId());
    }

    @Test
    void oneRunCannotCreateASecondTerminalAfterRelease() {
        TerminalSandbox released = terminal(TerminalSandbox.STATUS_RELEASED);
        when(repository.findByInvocationId(any())).thenReturn(Optional.empty());
        when(repository.findByRunId(runId())).thenReturn(Optional.of(released));

        CpApiException error = assertThrows(CpApiException.class, () -> registry.begin(invocation()));

        assertEquals("TERMINAL_ALREADY_REGISTERED", error.getCode());
        verify(repository, never()).saveAndFlush(any(TerminalSandbox.class));
    }

    @Test
    void beginWithoutRunContextIsRefusedInsteadOfWritingARow() {
        McpInvocation missingRun = invocation();
        missingRun.setRunId(null);

        CpApiException error = assertThrows(CpApiException.class,
                () -> registry.begin(missingRun));

        assertEquals("TERMINAL_CONTEXT_INCOMPLETE", error.getCode());
        verify(repository, never()).saveAndFlush(any(TerminalSandbox.class));
    }

    @Test
    void beginWithMalformedRunContextIsRefusedInsteadOfWritingARow() {
        McpInvocation malformedRun = invocation();
        malformedRun.setRunId("not-a-uuid");

        CpApiException error = assertThrows(CpApiException.class,
                () -> registry.begin(malformedRun));

        assertEquals("TERMINAL_CONTEXT_INCOMPLETE", error.getCode());
        verify(repository, never()).saveAndFlush(any(TerminalSandbox.class));
    }

    @Test
    void activationParsesTheRealResultAndKeepsOsIdentityOpaque() {
        TerminalSandbox pending = terminal(TerminalSandbox.STATUS_PENDING);
        when(repository.findByInvocationId(invocationId())).thenReturn(Optional.of(pending));
        when(repository.findByTerminalId("term-1")).thenReturn(Optional.empty());
        when(repository.save(any(TerminalSandbox.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        registry.activate(invocationId(), """
                {"jsonrpc":"2.0","id":1,"result":{"structuredContent":{
                  "terminalId":"term-1",
                  "sandboxId":"iso:abc",
                  "ephemeralWorkspacePath":"C:/staging/iso:abc",
                  "runId":"%s",
                  "agentUserName":"mxc-agent-1",
                  "agentUserSid":"S-1-5-21-1"
                }}}
                """.formatted(runId()));

        assertEquals(TerminalSandbox.STATUS_ACTIVE, pending.getStatus());
        assertEquals("term-1", pending.getTerminalId());
        assertEquals("iso:abc", pending.getSandboxId());
        assertEquals("mxc-agent-1", pending.getAgentUserName());
        assertEquals("S-1-5-21-1", pending.getAgentUserSid());
    }

    @Test
    void unparseableStartBecomesFailedInsteadOfSilentlyActive() {
        TerminalSandbox pending = terminal(TerminalSandbox.STATUS_PENDING);
        when(repository.findByInvocationId(invocationId())).thenReturn(Optional.of(pending));
        when(repository.save(any(TerminalSandbox.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        registry.activate(invocationId(), "{\"result\":{\"content\":[]}}");

        assertEquals(TerminalSandbox.STATUS_FAILED, pending.getStatus());
        assertEquals("TERMINAL_RESULT_INCOMPLETE", pending.getStatusReason());
        assertNotNull(pending.getFailedAt());
    }

    @Test
    void failureIsFinalAndIdempotentForOneInvocation() {
        TerminalSandbox pending = terminal(TerminalSandbox.STATUS_PENDING);
        when(repository.findByInvocationId(invocationId())).thenReturn(Optional.of(pending));
        when(repository.save(any(TerminalSandbox.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        registry.fail(invocationId(), "MCP_FORWARD_UNKNOWN", true);
        registry.fail(invocationId(), "LATE_DIFFERENT_REASON", false);

        assertEquals(TerminalSandbox.STATUS_UNKNOWN, pending.getStatus());
        assertEquals("MCP_FORWARD_UNKNOWN", pending.getStatusReason());
        assertNotNull(pending.getFailedAt());
    }

    @Test
    void retryFailureUpdatesTheSamePendingRowWithoutCreatingANewOne() {
        TerminalSandbox pending = terminal(TerminalSandbox.STATUS_PENDING);
        when(repository.findByInvocationId(invocationId())).thenReturn(Optional.of(pending));
        when(repository.save(any(TerminalSandbox.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        registry.fail(invocationId(), "HTTP_500", false);
        registry.activate(invocationId(), """
                {"result":{"structuredContent":{
                  "terminalId":"term-1",
                  "sandboxId":"iso:abc",
                  "ephemeralWorkspacePath":"C:/staging/iso:abc",
                  "runId":"%s"
                }}}
                """.formatted(runId()));

        assertEquals(TerminalSandbox.STATUS_FAILED, pending.getStatus());
        assertEquals("HTTP_500", pending.getStatusReason());
        verify(repository, org.mockito.Mockito.times(1)).save(any(TerminalSandbox.class));
    }

    @Test
    void closeReleasesTheSameInvocationRowAndRun() {
        TerminalSandbox active = terminal(TerminalSandbox.STATUS_ACTIVE);
        active.setTerminalId("term-1");
        when(repository.findByRunId(runId())).thenReturn(Optional.of(active));
        when(repository.save(any(TerminalSandbox.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        registry.closeByRun(runId(), "closed term-1");

        assertEquals(TerminalSandbox.STATUS_RELEASED, active.getStatus());
        assertEquals("TERMINAL_CLOSE", active.getReleaseReason());
        assertNotNull(active.getReleasedAt());
    }

    @Test
    void workspaceReleaseMarksOnlyLiveProjectionRowsReleased() {
        TerminalSandbox pending = terminal(TerminalSandbox.STATUS_PENDING);
        TerminalSandbox active = terminal(TerminalSandbox.STATUS_ACTIVE);
        when(repository.findByWorkspaceIdAndStatusIn(any(), any()))
                .thenReturn(List.of(pending, active));
        when(repository.save(any(TerminalSandbox.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        int released = registry.releaseWorkspace(workspaceId(), "USER_RELEASED");

        assertEquals(2, released);
        assertEquals(TerminalSandbox.STATUS_RELEASED, pending.getStatus());
        assertEquals(TerminalSandbox.STATUS_RELEASED, active.getStatus());
    }

    @Test
    void failedRuntimeReleaseMarksRowsUnknownNotReleased() {
        TerminalSandbox active = terminal(TerminalSandbox.STATUS_ACTIVE);
        when(repository.findByWorkspaceIdAndStatusIn(any(), any()))
                .thenReturn(List.of(active));
        when(repository.save(any(TerminalSandbox.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        int unknown = registry.unknownWorkspace(workspaceId(), "RUNTIME_RELEASE_UNREACHABLE");

        assertEquals(1, unknown);
        assertEquals(TerminalSandbox.STATUS_UNKNOWN, active.getStatus());
        assertEquals("RUNTIME_RELEASE_UNREACHABLE", active.getStatusReason());
        assertEquals(null, active.getReleasedAt());
    }

    @Test
    void startupRecoveryTurnsPendingIntoUnknownWithoutDeletingIt() {
        TerminalSandbox pending = terminal(TerminalSandbox.STATUS_PENDING);
        when(repository.findByStatus(TerminalSandbox.STATUS_PENDING))
                .thenReturn(List.of(pending));
        when(repository.save(any(TerminalSandbox.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        registry.recoverPendingOnStartup();

        assertEquals(TerminalSandbox.STATUS_UNKNOWN, pending.getStatus());
        assertEquals("CP_RESTART_PENDING", pending.getStatusReason());
        verify(repository, never()).delete(any(TerminalSandbox.class));
    }

    @Test
    void startupRecoverySkipsWhenProjectionTableIsAbsent() {
        when(repository.findByStatus(TerminalSandbox.STATUS_PENDING)).thenThrow(
                new org.springframework.dao.InvalidDataAccessResourceUsageException(
                        "missing projection table",
                        new java.sql.SQLException("undefined table", "42P01")));

        registry.recoverPendingOnStartup();

        verify(repository, never()).save(any(TerminalSandbox.class));
    }

    @Test
    void schemaClassificationOnlyAcceptsUndefinedTable() {
        assertTrue(TerminalSandboxRegistry.schemaUnavailable(
                new org.springframework.dao.InvalidDataAccessResourceUsageException(
                        "missing projection table",
                        new java.sql.SQLException("undefined table", "42P01"))));
        assertEquals(false, TerminalSandboxRegistry.schemaUnavailable(
                new org.springframework.dao.InvalidDataAccessResourceUsageException(
                        "connection lost",
                        new java.sql.SQLException("connection reset", "08006"))));
    }

    private static McpInvocation invocation() {
        McpInvocation invocation = new McpInvocation();
        invocation.setId(invocationId());
        invocation.setRunId(runId().toString());
        invocation.setSessionId("00000000-0000-0000-0000-0000000000a2");
        invocation.setWorkspaceId(workspaceId().toString());
        invocation.setUserId("00000000-0000-0000-0000-0000000000a4");
        return invocation;
    }

    private static TerminalSandbox terminal(String status) {
        TerminalSandbox row = new TerminalSandbox();
        row.setId(UUID.randomUUID());
        row.setInvocationId(invocationId());
        row.setRunId(runId());
        row.setSessionId(UUID.fromString("00000000-0000-0000-0000-0000000000a2"));
        row.setWorkspaceId(workspaceId());
        row.setUserId(UUID.fromString("00000000-0000-0000-0000-0000000000a4"));
        row.setSandboxId("iso:abc");
        row.setEphemeralWorkspacePath("C:/staging/iso:abc");
        row.setStatus(status);
        row.setStartedAt(Instant.now());
        return row;
    }

    private static UUID invocationId() {
        return UUID.fromString("00000000-0000-0000-0000-0000000000a1");
    }

    private static UUID runId() {
        return UUID.fromString("00000000-0000-0000-0000-0000000000b1");
    }

    private static UUID workspaceId() {
        return UUID.fromString("00000000-0000-0000-0000-0000000000a3");
    }
}
