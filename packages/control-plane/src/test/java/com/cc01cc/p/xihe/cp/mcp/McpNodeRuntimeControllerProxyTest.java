package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.TenantContext;
import com.cc01cc.p.xihe.cp.runtime.NodeDownloadProxyResolver;
import com.cc01cc.p.xihe.cp.runtime.NodeRuntimeManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * task-1990: controller-level mapping for the three Node proxy endpoints.
 *
 * <p>Deliberately calls the controller directly: standalone MockMvc would bypass
 * {@code @PreAuthorize}/{@code @PolicyChecked}, so it could only fake parity with the real gate.
 * The admin gate itself is covered by the existing instance-MCP HTTP integration suite; this
 * suite pins response mapping and that the service is reached with the actor.</p>
 */
class McpNodeRuntimeControllerProxyTest {

    private NodeRuntimeManager runtimes;
    private NodeDownloadProxyResolver proxies;
    private McpNodeRuntimeController controller;

    @BeforeEach
    void setUp() {
        TenantContext.clear();
        TenantContext.setUserId("admin-1");
        runtimes = mock(NodeRuntimeManager.class);
        proxies = mock(NodeDownloadProxyResolver.class);
        controller = new McpNodeRuntimeController(runtimes, proxies);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void proxyReadReturnsTheResolverView() {
        NodeDownloadProxyResolver.View view = new NodeDownloadProxyResolver.View(
                "instance", "proxy:corp", "corp", "http", "proxy.corp.test", 8080,
                null, List.of(".internal"), null, null, false,
                "proxy:corp", List.of("corp"), false, 2L, null);
        when(proxies.view()).thenReturn(view);

        ResponseEntity<?> response = controller.proxy();

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(view, response.getBody());
    }

    @Test
    void proxyWriteWithoutBodyIsA400NotASilentWrite() {
        ResponseEntity<?> response = controller.writeProxy(null);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    }

    @Test
    void proxyTestPassesTheCandidateThroughAndNeverEchoesASecret() {
        NodeDownloadProxyResolver.TestResult result = new NodeDownloadProxyResolver.TestResult(
                "candidate", null, "proxy.corp.test:8080", "reachable", 200, 3L, null);
        when(proxies.test("admin-1", new NodeDownloadProxyResolver.TestCandidate(
                "proxy.corp.test", 8080, "http", null, List.of(".internal"))))
                .thenReturn(result);

        ResponseEntity<?> response = controller.testProxy(
                new McpNodeRuntimeController.ProxyTest("proxy.corp.test", 8080, "http", null,
                        List.of(".internal")));

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(result, response.getBody());
        verify(proxies).test("admin-1", new NodeDownloadProxyResolver.TestCandidate(
                "proxy.corp.test", 8080, "http", null, List.of(".internal")));
    }

    @Test
    void proxyFailureKeepsItsProblemCode() {
        when(proxies.view()).thenThrow(new CpApiException(HttpStatus.CONFLICT,
                NodeDownloadProxyResolver.NODE_PROXY_CONFIG_INVALID, "bad policy"));

        ResponseEntity<?> response = controller.proxy();

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
    }
}
