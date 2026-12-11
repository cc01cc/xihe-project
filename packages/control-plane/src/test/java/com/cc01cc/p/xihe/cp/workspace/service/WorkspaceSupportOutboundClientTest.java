package com.cc01cc.p.xihe.cp.workspace.service;

import com.cc01cc.p.xihe.cp.principal.service.AgentPrincipalService;
import com.cc01cc.p.xihe.cp.auth.service.MultiuserUsageService;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.ConfigService;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.event.WorkspaceEventManager;
import com.cc01cc.p.xihe.cp.operation.JobStateService;
import com.cc01cc.p.xihe.cp.policy.AuthzContext;
import com.cc01cc.p.xihe.cp.policy.WorkspaceMembershipService;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceAgentRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRepository;
import com.cc01cc.p.xihe.cp.workspace.repository.WorkspaceRootRepository;
import com.cc01cc.p.xihe.cp.support.TestRestClient;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class WorkspaceSupportOutboundClientTest {

    @Test
    void cleanupNotificationPostsStorageRefAndParsesAliveJobs() {
        TestRestClient rest = new TestRestClient();
        RestClient.Builder builder = rest.restClientBuilder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://runtime/internal/v1/runtime/workspaces/delete"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Runtime-Inbound-Token", "service-secret"))
                .andExpect(content().json(
                        "{\"workspaceId\":\"ws-1\",\"storageRef\":\"storage-1\"}", true))
                .andRespond(withSuccess(
                        "{\"jobsEnumerationFailed\":false,\"jobIds\":[\"job-1\",\"job-2\"]}",
                        MediaType.APPLICATION_JSON));

        Set<String> alive = lifecycle(builder.build())
                .notifyRuntimeDeleteBestEffort("ws-1", "storage-1");

        assertEquals(Set.of("job-1", "job-2"), alive);
        server.verify();
    }

    @Test
    void cleanupNotificationFailsOpenOnServerError() {
        TestRestClient rest = new TestRestClient();
        RestClient.Builder builder = rest.restClientBuilder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://runtime/internal/v1/runtime/workspaces/delete"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertNull(lifecycle(builder.build()).notifyRuntimeDeleteBestEffort("ws-1", null));
        server.verify();
    }

    @Test
    void directAttachProbePostsRuntimePathAndPreservesAvailableSnapshot() {
        TestRestClient rest = new TestRestClient();
        RestClient.Builder builder = rest.restClientBuilder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(
                        "http://runtime/internal/v1/runtime/capabilities/direct-attach/probe"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Runtime-Inbound-Token", "service-secret"))
                .andExpect(content().json(
                        "{\"storageMode\":\"direct_attach\",\"hostPath\":\"/host/ws\","
                                + "\"executionMode\":\"windows-host\"}", true))
                .andRespond(withSuccess(
                        "{\"contractVersion\":\"v1\",\"backendKind\":\"windows-host\",\"available\":true}",
                        MediaType.APPLICATION_JSON));

        Map<String, Object> snapshot = probe(builder.build()).probeDirectAttachSnapshot(
                "direct_attach", "/host/ws", "windows-host");

        assertEquals("v1", snapshot.get("contractVersion"));
        assertEquals(Boolean.TRUE, snapshot.get("available"));
        server.verify();
    }

    @Test
    void directAttachProbePreservesRuntimePathRejectionAsInvalidHostPath() {
        TestRestClient rest = new TestRestClient();
        RestClient.Builder builder = rest.restClientBuilder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(
                        "http://runtime/internal/v1/runtime/capabilities/direct-attach/probe"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"code\":\"INVALID_REQUEST\","
                                + "\"detail\":\"hostPath must be an existing directory\"}"));

        CpApiException error = assertThrows(CpApiException.class,
                () -> probe(builder.build()).probeDirectAttachSnapshot(
                        "direct_attach", "/host/ws", "windows-host"));

        assertEquals(HttpStatus.BAD_REQUEST, error.getStatus());
        assertEquals("INVALID_HOST_PATH", error.getCode());
        assertTrue(error.getMessage().contains("hostPath must be an existing directory"));
        server.verify();
    }

    private static WorkspaceLifecycleSupport lifecycle(RestClient restClient) {
        return new WorkspaceLifecycleSupport(workspaceService(restClient));
    }

    private static WorkspaceProbeSupport probe(RestClient restClient) {
        return new WorkspaceProbeSupport(workspaceService(restClient));
    }

    private static WorkspaceService workspaceService(RestClient restClient) {
        ObjectProvider<AgentPrincipalService> principals =
                new DefaultListableBeanFactory().getBeanProvider(AgentPrincipalService.class);
        return new WorkspaceService(
                mock(WorkspaceRepository.class),
                mock(WorkspaceRootRepository.class),
                mock(WorkspaceMembershipService.class),
                mock(WorkspaceExecutionSpecService.class),
                restClient,
                "http://runtime",
                "service-secret",
                mock(JobStateService.class),
                new tools.jackson.databind.ObjectMapper(),
                mock(WorkspaceEventManager.class),
                mock(AuditLogger.class),
                mock(AuthzContext.class),
                mock(EntityManager.class),
                mock(ConfigService.class),
                principals,
                mock(WorkspaceAgentRepository.class),
                mock(PlatformTransactionManager.class),
                new WorkspaceEnvPolicy(),
                mock(MultiuserUsageService.class));
    }
}
