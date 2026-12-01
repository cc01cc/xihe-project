package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.entity.McpInvocation;
import com.cc01cc.p.xihe.cp.entity.TerminalSandbox;
import com.cc01cc.p.xihe.cp.repository.TerminalSandboxRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
    void terminalStartRecordsTheOpaqueSandboxAndSharedStagingPath() {
        when(repository.findByTerminalId("term-1")).thenReturn(Optional.empty());
        when(repository.save(any(TerminalSandbox.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        registry.observe(invocation(), "terminal_start", """
                {"jsonrpc":"2.0","id":1,"result":{"structuredContent":{
                  "terminalId":"term-1",
                  "sandboxId":"iso:abc",
                  "ephemeralWorkspacePath":"C:/staging/iso:abc",
                  "agentUserName":"mxc-agent-1",
                  "agentUserSid":"S-1-5-21-1"
                }}}
                """);

        ArgumentCaptor<TerminalSandbox> saved = ArgumentCaptor.forClass(TerminalSandbox.class);
        verify(repository).save(saved.capture());
        TerminalSandbox row = saved.getValue();
        assertEquals("term-1", row.getTerminalId());
        assertEquals("iso:abc", row.getSandboxId());
        assertEquals("C:/staging/iso:abc", row.getEphemeralWorkspacePath());
        assertEquals(TerminalSandbox.STATUS_ACTIVE, row.getStatus());
        assertEquals(UUID.fromString("00000000-0000-0000-0000-0000000000a1"), row.getRunId());
        assertEquals("mxc-agent-1", row.getAgentUserName());
        assertEquals("S-1-5-21-1", row.getAgentUserSid());
    }

    @Test
    void terminalCloseMarksTheRowReleasedAndIsIdempotent() {
        TerminalSandbox active = terminal("term-1", TerminalSandbox.STATUS_ACTIVE);
        when(repository.findByTerminalId("term-1")).thenReturn(Optional.of(active));
        when(repository.save(any(TerminalSandbox.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        registry.observe(invocation(), "terminal_close", """
                {"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"closed term-1"}]}}
                """);

        assertEquals(TerminalSandbox.STATUS_RELEASED, active.getStatus());
        assertNotNull(active.getReleasedAt());
    }

    @Test
    void duplicateStartNeverReactivatesReleasedTerminal() {
        TerminalSandbox released = terminal("term-1", TerminalSandbox.STATUS_RELEASED);
        when(repository.findByTerminalId("term-1")).thenReturn(Optional.of(released));

        registry.observe(invocation(), "terminal_start", """
                {"result":{"structuredContent":{
                  "terminalId":"term-1",
                  "sandboxId":"iso:abc",
                  "ephemeralWorkspacePath":"C:/staging/iso:abc"
                }}}
                """);

        assertEquals(TerminalSandbox.STATUS_RELEASED, released.getStatus());
        verify(repository, never()).save(any(TerminalSandbox.class));
    }

    @Test
    void nonTerminalToolsAreIgnored() {
        registry.observe(invocation(), "read_file", "{}");
        verify(repository, never()).save(any(TerminalSandbox.class));
    }

    private static McpInvocation invocation() {
        McpInvocation invocation = new McpInvocation();
        invocation.setId(UUID.randomUUID());
        invocation.setRunId("00000000-0000-0000-0000-0000000000a1");
        invocation.setSessionId("00000000-0000-0000-0000-0000000000a2");
        invocation.setWorkspaceId("00000000-0000-0000-0000-0000000000a3");
        invocation.setUserId("00000000-0000-0000-0000-0000000000a4");
        return invocation;
    }

    private static TerminalSandbox terminal(String id, String status) {
        TerminalSandbox row = new TerminalSandbox();
        row.setId(UUID.randomUUID());
        row.setTerminalId(id);
        row.setSandboxId("iso:abc");
        row.setEphemeralWorkspacePath("C:/staging/iso:abc");
        row.setStatus(status);
        row.setStartedAt(Instant.now());
        return row;
    }
}
