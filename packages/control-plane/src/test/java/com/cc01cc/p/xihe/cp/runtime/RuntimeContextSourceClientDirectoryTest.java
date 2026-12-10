package com.cc01cc.p.xihe.cp.runtime;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import com.cc01cc.p.xihe.cp.support.TestRestClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RuntimeContextSourceClientDirectoryTest {
    @Test
    void postsExistingListRouteAndParsesTypedEntries() {
        TestRestClient rest = new TestRestClient();
        RestClient.Builder builder = rest.restClientBuilder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RuntimeContextSourceClient client = new RuntimeContextSourceClient(builder.build(), "http://runtime", "service-secret");
        server.expect(requestTo("http://runtime/internal/v1/runtime/workspaces/ws-1/files/list"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Runtime-Inbound-Token", "service-secret"))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(content().json("{\"path\":\"src\"}"))
                .andRespond(withSuccess("{\"entries\":[{\"name\":\"A.md\",\"path\":\"src/A.md\","
                        + "\"is_dir\":false,\"is_symlink\":false}]}", MediaType.APPLICATION_JSON));
        var result = client.listDirectory("ws-1", "src");
        assertEquals("ready", result.status());
        assertEquals("src/A.md", result.entries().getFirst().path());
        assertEquals(200, result.httpStatus());
        server.verify();
    }

    @Test
    void fourHundredAndMalformedBodiesFailClosedWithoutRetry() {
        TestRestClient rest = new TestRestClient();
        RestClient.Builder builder = rest.restClientBuilder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RuntimeContextSourceClient client = new RuntimeContextSourceClient(builder.build(), "http://runtime", "token");
        server.expect(requestTo("http://runtime/internal/v1/runtime/workspaces/ws-1/files/list"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.FORBIDDEN));
        var denied = client.listDirectory("ws-1", ".");
        assertEquals("failed", denied.status());
        assertEquals(403, denied.httpStatus());
        server.verify();

        TestRestClient malformedRest = new TestRestClient();
        RestClient.Builder malformedBuilder = malformedRest.restClientBuilder();
        MockRestServiceServer malformedServer = MockRestServiceServer.bindTo(malformedBuilder).build();
        RuntimeContextSourceClient malformed = new RuntimeContextSourceClient(
                malformedBuilder.build(), "http://runtime", "token");
        malformedServer.expect(requestTo("http://runtime/internal/v1/runtime/workspaces/ws-1/files/list"))
                .andRespond(withSuccess("{\"unexpected\":[]}", MediaType.APPLICATION_JSON));
        var malformedResult = malformed.listDirectory("ws-1", ".");
        assertEquals("failed", malformedResult.status());
        assertTrue(malformedResult.entries().isEmpty());
        malformedServer.verify();
    }
}
