package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.chat.ChatRunStatusReadService;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** task-1595: a missing run responder is a deny, never a Session PRIMARY fallback. */
class McpProxyResponderResolverTest {

    @Test
    void resolvesTheRunsOwnPrincipalStamp() {
        UUID runId = UUID.randomUUID();
        UUID responder = UUID.randomUUID();
        ChatRunStatusReadService runs = mock(ChatRunStatusReadService.class);
        when(runs.agentPrincipalIdByRunId(runId.toString())).thenReturn(Optional.of(responder));

        assertEquals(Optional.of(responder.toString()),
                new McpProxyResponderResolver(runs).resolve(runId.toString()));
    }

    @Test
    void blankRunIdFailsClosedWithoutReadingTheRunStore() {
        ChatRunStatusReadService runs = mock(ChatRunStatusReadService.class);
        McpProxyResponderResolver resolver = new McpProxyResponderResolver(runs);

        assertTrue(resolver.resolve(null).isEmpty());
        assertTrue(resolver.resolve("  ").isEmpty());
        verifyNoInteractions(runs);
    }

    @Test
    void unknownOrPrincipallessRunFailsClosed() {
        String runId = UUID.randomUUID().toString();
        ChatRunStatusReadService runs = mock(ChatRunStatusReadService.class);
        when(runs.agentPrincipalIdByRunId(runId)).thenReturn(Optional.empty());

        assertTrue(new McpProxyResponderResolver(runs).resolve(runId).isEmpty());
    }

    @Test
    void unreadableOrMalformedRunFailsClosed() {
        String unreadableRun = UUID.randomUUID().toString();
        String malformedRun = "not-a-uuid";
        ChatRunStatusReadService runs = mock(ChatRunStatusReadService.class);
        when(runs.agentPrincipalIdByRunId(unreadableRun))
                .thenThrow(new IllegalStateException("run store unavailable"));
        when(runs.agentPrincipalIdByRunId(malformedRun))
                .thenThrow(new IllegalArgumentException("invalid run id"));
        McpProxyResponderResolver resolver = new McpProxyResponderResolver(runs);

        assertTrue(resolver.resolve(unreadableRun).isEmpty());
        assertTrue(resolver.resolve(malformedRun).isEmpty());
    }
}
