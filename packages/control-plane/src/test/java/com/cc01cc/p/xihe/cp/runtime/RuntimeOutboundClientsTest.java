package com.cc01cc.p.xihe.cp.runtime;

import com.cc01cc.p.xihe.cp.importjob.entity.WorkspaceImport;
import com.cc01cc.p.xihe.cp.support.TestRestClient;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RuntimeOutboundClientsTest {

    @Test
    void sourceDirectoryPreservesRuntimeBadRequest() {
        RestClient.Builder builder = new TestRestClient().restClientBuilder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://runtime/internal/v1/runtime/source-directory"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body("{\"code\":\"INVALID_REQUEST\",\"detail\":\"source path is not readable\"}"));
        RuntimeWorkspaceImportClient client = new RuntimeWorkspaceImportClient(
                builder.build(), new tools.jackson.databind.ObjectMapper(), "http://runtime", "service-secret");
        var error = assertThrows(com.cc01cc.p.xihe.cp.config.CpApiException.class,
                () -> client.listSourceDirectory("C:/missing"));
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatus());
        assertEquals("INVALID_REQUEST", error.getCode());
        assertEquals("source path is not readable", error.getMessage());
        server.verify();
    }

    @Test
    void fileClientReadsWritesAndDeletesWithOriginalHeadersAndBodies() {
        TestRestClient rest = new TestRestClient();
        RestClient.Builder builder = rest.restClientBuilder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://runtime/internal/v1/runtime/workspaces/ws-1/files/read"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Runtime-Inbound-Token", "service-secret"))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(content().json("{\"path\":\"README.md\"}"))
                .andRespond(withSuccess("{\"content\":\"hello\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(
                        "http://runtime/internal/v1/runtime/workspaces/ws-1/files/write/data.bin?rootId=root-1"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Runtime-Inbound-Token", "service-secret"))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(header("Content-Type", MediaType.APPLICATION_OCTET_STREAM_VALUE))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://runtime/internal/v1/runtime/workspaces/ws-1/files/delete"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("{\"path\":\"README.md\",\"rootId\":\"root-1\"}"))
                .andRespond(withStatus(HttpStatus.CONFLICT));
        RuntimeWorkspaceFileClient client = new RuntimeWorkspaceFileClient(
                builder.build(), "http://runtime", "service-secret");
        assertEquals("hello", client.readText("ws-1", "README.md").orElseThrow());
        assertTrue(client.writeBinary("ws-1", "root-1", "data.bin", new byte[] {1, 2, 3}));
        assertFalse(client.deleteFile("ws-1", "root-1", "README.md"));
        server.verify();
    }

    @Test
    void importClientStartsAndReadsStatusWithOriginalRoutes() {
        TestRestClient rest = new TestRestClient();
        RestClient.Builder builder = rest.restClientBuilder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        WorkspaceImport record = new WorkspaceImport(
                java.util.UUID.randomUUID(), "owner-1", "/source", "[]", "idem-1");

        String importPath = "/internal/v1/runtime/workspaces/" + record.getWorkspaceId() + "/imports";
        server.expect(requestTo("http://runtime" + importPath))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Runtime-Inbound-Token", "service-secret"))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(content().json("{\"importId\":\"" + record.getId()
                        + "\",\"sourcePath\":\"/source\",\"excludeRules\":[]}", true))
                .andRespond(withSuccess("{\"state\":\"queued\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://runtime" + importPath + "/" + record.getId()))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Runtime-Inbound-Token", "service-secret"))
                .andExpect(headerDoesNotExist("Authorization"))
                .andRespond(withSuccess("{\"state\":\"running\"}", MediaType.APPLICATION_JSON));
        RuntimeWorkspaceImportClient client = new RuntimeWorkspaceImportClient(
                builder.build(), new tools.jackson.databind.ObjectMapper(),
                "http://runtime", "service-secret");
        assertEquals("queued", client.start(record).orElseThrow().get("state"));
        assertEquals("running", client.status(record.getWorkspaceId().toString(),
                record.getId().toString()).orElseThrow().get("state"));
        server.verify();
    }

    @Test
    void importClientCancelsAndListsSourceDirectoryWithOriginalRoutes() {
        TestRestClient rest = new TestRestClient();
        RestClient.Builder builder = rest.restClientBuilder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(
                        "http://runtime/internal/v1/runtime/workspaces/ws-1/imports/import-1/cancel"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Runtime-Inbound-Token", "service-secret"))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(content().json("{}", true))
                .andRespond(withSuccess("{\"state\":\"cancelled\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://runtime/internal/v1/runtime/source-directory"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Runtime-Inbound-Token", "service-secret"))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(content().json("{\"path\":\"C:/source\"}", true))
                .andRespond(withSuccess(
                        "{\"entries\":[{\"name\":\"src\",\"isDirectory\":true}]}",
                        MediaType.APPLICATION_JSON));

        RuntimeWorkspaceImportClient client = new RuntimeWorkspaceImportClient(
                builder.build(), new tools.jackson.databind.ObjectMapper(),
                "http://runtime", "service-secret");
        assertEquals("cancelled", client.cancel("ws-1", "import-1").orElseThrow().get("state"));
        assertEquals("src", ((java.util.List<?>) client.listSourceDirectory("C:/source")
                .orElseThrow().get("entries")).getFirst() instanceof java.util.Map<?, ?> entry
                ? entry.get("name") : null);
        server.verify();
    }

    @Test
    void deleteSandboxPreservesOriginalRouteAndBody() {
        TestRestClient rest = new TestRestClient();
        RestClient.Builder builder = rest.restClientBuilder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://runtime/internal/v1/runtime/workspaces/delete"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Runtime-Inbound-Token", "service-secret"))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(header("Content-Type", MediaType.APPLICATION_JSON_VALUE))
                .andExpect(content().json("{\"workspaceId\":\"ws-1\"}", true))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        RuntimeWorkspaceClient client = new RuntimeWorkspaceClient(
                builder.build(), "http://runtime", "service-secret");
        assertTrue(client.deleteSandbox("ws-1"));
        server.verify();
    }

    @Test
    void releaseAndRegisterPreserveRuntimePayloadAndFailureSemantics() {
        TestRestClient rest = new TestRestClient();
        RestClient.Builder builder = rest.restClientBuilder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("http://runtime/internal/v1/runtime/workspaces/ws-1/release"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("{\"releaseOperationId\":\"release-1\"}", true))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"code\":\"RELEASE_CONFLICT\",\"detail\":\"already releasing\"}"));
        server.expect(requestTo("http://runtime/internal/v1/runtime/workspaces"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json(
                        "{\"workspaceId\":\"ws-1\",\"workspacePath\":\"/host/ws\","
                                + "\"executionMode\":\"windows-host\","
                                + "\"roots\":[{\"id\":\"root-1\",\"path\":\"/host/ws\"}]}", true))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        RuntimeWorkspaceClient client = new RuntimeWorkspaceClient(
                builder.build(), "http://runtime", "service-secret");
        RuntimeWorkspaceClient.ReleaseResult release = client.release("ws-1", "release-1");
        assertEquals(400, release.httpStatus());
        assertEquals("RELEASE_CONFLICT", release.problemCode());
        assertEquals("already releasing", release.problemDetail());
        assertFalse(release.unreachable());
        assertTrue(client.registerWorkspace("ws-1", "/host/ws", "windows-host",
                java.util.List.of(Map.of("id", "root-1", "path", "/host/ws"))));
        server.verify();
    }
}

