package com.cc01cc.p.xihe.cp.mcp.proxy;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

class McpProxyProtocolSseTest {

    private final McpProxyProtocol protocol = new McpProxyProtocol(new ObjectMapper());

    @Test
    void unwrapsRemoteMcpEventWithAllSseFieldsAndCrlf() {
        String body = ": keep-alive\r\n"
                + "event: message\r\n"
                + "id: 42\r\n"
                + "retry: 1500\r\n"
                + "data: {\"jsonrpc\":\"2.0\",\"id\":42,\r\n"
                + "data: \"result\":{\"protocolVersion\":\"2026-07-28\",\r\n"
                + "data: \"tools\":[]}}\r\n"
                + "\r\n";
        String expected = "{\"jsonrpc\":\"2.0\",\"id\":42,\n"
                + "\"result\":{\"protocolVersion\":\"2026-07-28\",\n"
                + "\"tools\":[]}}";
        assertEquals(expected, protocol.unwrapSseToJson(body));
    }

    @Test
    void keepsLastCompleteEventAndIgnoresUnterminatedTail() {
        String body = "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"n\":1}}\n\n"
                + "event: message\n"
                + "data: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"n\":2}}\n\n"
                + "data: {\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"n\":3}}\n";
        assertEquals("{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"n\":2}}",
                protocol.unwrapSseToJson(body));
    }

    @Test
    void supportsCrLineEndingsAndDataWithoutOptionalSpace() {
        String body = "event: message\rdata:{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{}}\r\r";
        assertEquals("{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{}}",
                protocol.unwrapSseToJson(body));
    }

    @Test
    void leavesNonSseBodyUntouched() {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}";
        assertEquals(body, protocol.unwrapSseToJson(body));
    }
}
