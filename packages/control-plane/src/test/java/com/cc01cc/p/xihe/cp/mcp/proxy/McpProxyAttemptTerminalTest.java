package com.cc01cc.p.xihe.cp.mcp.proxy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.mcp.LineageInvocationService;
import com.cc01cc.p.xihe.cp.mcp.McpInvocationService;
import com.cc01cc.p.xihe.cp.mcp.McpProxyController.AccessContext;
import com.cc01cc.p.xihe.cp.mcp.proxy.McpProxyTypes.McpDispatch;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.http.HttpHeaders;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class McpProxyAttemptTerminalTest {

    private static final String BODY = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\"}";
    private static final String TOOL_CALL_ID = "00000000-0000-0000-0000-0000000000c1";
    private static final UUID INVOCATION_ID =
            UUID.fromString("00000000-0000-0000-0000-0000000000a1");
    private static final UUID ATTEMPT_ID =
            UUID.fromString("00000000-0000-0000-0000-0000000000d1");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final McpInvocationService invocations = mock(McpInvocationService.class);
    private final LineageInvocationService lineage = mock(LineageInvocationService.class);
    private final McpProxySupport support = mock(McpProxySupport.class);
    private final McpProxyAuth auth = mock(McpProxyAuth.class);
    private final McpProxyAttempt attempt =
            new McpProxyAttempt(objectMapper, invocations, lineage, support, auth);

    @Test
    void terminalStartBeginsTheProjectionBeforeAnyDispatchAttempt() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", "00000000-0000-0000-0000-0000000000b1");
        when(auth.extractMethod(BODY)).thenReturn("tools/call");
        when(auth.extractToolName(BODY)).thenReturn("terminal_start");
        when(support.canonicalToolCallId(headers, BODY)).thenReturn(TOOL_CALL_ID);
        when(invocations.findAgentInvocation(headers.getFirst("X-Chat-Run-Id"), TOOL_CALL_ID))
                .thenReturn(Optional.of(INVOCATION_ID));
        when(invocations.startDispatchAttempt(INVOCATION_ID, null))
                .thenReturn(Optional.of(ATTEMPT_ID));

        McpDispatch dispatch = attempt.startMcpDispatch(
                BODY, headers, "session", access(), null, true);

        InOrder order = inOrder(invocations);
        order.verify(invocations).beginTerminalSandbox(INVOCATION_ID);
        order.verify(invocations).startDispatchAttempt(INVOCATION_ID, null);
        assertEquals(INVOCATION_ID, dispatch.invocationId());
        assertTrue(dispatch.terminalProjection());
    }

    @Test
    void terminalStartWithoutInvocationFailsClosedBeforeRuntime() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", "00000000-0000-0000-0000-0000000000b1");
        when(auth.extractMethod(BODY)).thenReturn("tools/call");
        when(auth.extractToolName(BODY)).thenReturn("terminal_start");
        when(support.canonicalToolCallId(headers, BODY)).thenReturn(TOOL_CALL_ID);
        when(invocations.findAgentInvocation(any(), any())).thenReturn(Optional.empty());

        CpApiException error = assertThrows(CpApiException.class,
                () -> attempt.startMcpDispatch(BODY, headers, "session", access(), null, true));

        assertEquals("TERMINAL_INVOCATION_REQUIRED", error.getCode());
        verify(invocations, never()).beginTerminalSandbox(any());
        verify(invocations, never()).startDispatchAttempt(any(), any());
    }

    @Test
    void runLeaseReadsTheCanonicalHeaderAndForwardsIt() {
        String lease = "xhlease.v1.payload.signature";
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", "00000000-0000-0000-0000-0000000000b1");
        headers.set("x-xh-run-lease", lease);

        assertEquals(lease, attempt.runLease(headers));

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost/"));
        assertTrue(attempt.attachRunLease(headers, builder));
        assertEquals(lease, builder.build().headers()
                .firstValue("X-XH-Run-Lease").orElseThrow());
    }

    @Test
    void runLeaseDoesNotReadTheAuthorizationBearer() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Chat-Run-Id", "00000000-0000-0000-0000-0000000000b1");
        headers.setBearerAuth("xhlease.v1.payload.signature");

        assertNull(attempt.runLease(headers));
    }

    private static AccessContext access() {
        return new AccessContext(
                "00000000-0000-0000-0000-0000000000a3",
                "00000000-0000-0000-0000-0000000000a4",
                "00000000-0000-0000-0000-0000000000a2",
                true);
    }
}
